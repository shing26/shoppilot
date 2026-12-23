package com.shoppilot.gateway.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.SessionStore;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmException;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.view.ToolStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AC-MEM-1：摘要 + 槽位双轨、业务查询优先、删除不复活、摘要降级与长结果检查点。
 */
class ConversationMemoryServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> redisStore = new HashMap<>();
    private StringRedisTemplate redis;
    private GatewayProperties properties;
    private LlmGateway llm;
    private SessionStore sessionStore;
    private ConversationMemoryService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> redisStore.get(call.getArgument(0)));
        doAnswer(call -> {
            redisStore.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(call -> redisStore.remove(call.getArgument(0)) != null);

        properties = mock(GatewayProperties.class);
        when(properties.llm()).thenReturn(new GatewayProperties.Llm(
                "local", "http://127.0.0.1:1", "", "test-model", 0.0,
                Duration.ofSeconds(1), Duration.ofSeconds(1), 100000,
                "", "", Duration.ofSeconds(1), Duration.ofSeconds(1), 0,
                "", "", ""));
        when(properties.agent()).thenReturn(new GatewayProperties.Agent(4, 2, Duration.ofMinutes(30), 6));
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:1", "internal", Duration.ofSeconds(1), Duration.ofSeconds(1)));
        llm = mock(LlmGateway.class);
        sessionStore = mock(SessionStore.class);
        service = new ConversationMemoryService(redis, mapper, properties, llm,
                HttpClient.newHttpClient(), sessionStore);
    }

    @AfterEach
    void clearIdentity() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("业务查询槽位优先于买家自述：买家换单号不会覆盖已查到的权威值")
    void businessQuerySlotsBeatBuyerStatements() {
        service.processToolResult("T001", "C001", "conv-1", ToolName.QUERY_ORDER_DETAIL, ToolStatus.OK,
                orderDetail("90001", "PAID"));

        service.updateAfterTurn("T001", "C001", "conv-1", "订单 90002 我要退款", "请稍等", List.of());

        ConversationMemoryService.MemoryState state = service.getState("T001", "C001", "conv-1");
        assertThat(state.orderNo()).contains("90001");
        assertThat(state.slots().get("orderNo").trusted()).isTrue();
        assertThat(state.slots().get("orderNo").source()).isEqualTo("business_query");

        service.processToolResult("T001", "C001", "conv-1", ToolName.QUERY_ORDER_DETAIL, ToolStatus.OK,
                orderDetail("90002", "SHIPPED"));
        assertThat(service.getState("T001", "C001", "conv-1").orderNo()).contains("90002");
    }

    @Test
    @DisplayName("摘要调用单独记账，并注入坐席参考提示且声明业务查询优先")
    void summaryTokensAndPromptReference() {
        when(llm.complete(any())).thenReturn(new LlmTypes.Reply(
                "买家咨询订单 90001 的退款，已说明需人工审核。", List.of(), 120, 30, null));
        List<SessionStore.Turn> evicted = List.of(
                new SessionStore.Turn("user", "订单 90001 什么状态"),
                new SessionStore.Turn("assistant", "已支付"),
                new SessionStore.Turn("user", "我要退款"),
                new SessionStore.Turn("assistant", "需要人工审核"));

        ConversationMemoryService.MemoryUpdate update =
                service.updateAfterTurn("T001", "C001", "conv-summary", "订单 90001 我要退款", "已受理", evicted);

        assertThat(update.promptTokens()).isEqualTo(120);
        assertThat(update.completionTokens()).isEqualTo(30);
        assertThat(service.usage("T001", "C001", "conv-summary").promptTokens()).isEqualTo(120);
        ConversationMemoryService.MemoryState state = service.getState("T001", "C001", "conv-summary");
        assertThat(state.status()).isEqualTo("ACTIVE");
        assertThat(state.summary()).contains("买家咨询订单 90001 的退款");

        String reference = service.promptReference("T001", "C001", "conv-summary");
        assertThat(reference).contains("较早对话概括").contains("买家咨询订单 90001 的退款");
        assertThat(reference).contains("业务查询结果").contains("业务查询为准");
    }

    @Test
    @DisplayName("摘要模型失败降级为截断摘要且不丢槽位、不计摘要 token")
    void summaryFailureFallsBackWithoutDroppingSlots() {
        when(llm.complete(any())).thenThrow(LlmException.unavailable("model down", null));
        List<SessionStore.Turn> evicted = List.of(
                new SessionStore.Turn("user", "a"), new SessionStore.Turn("assistant", "b"),
                new SessionStore.Turn("user", "c"), new SessionStore.Turn("assistant", "d"));

        service.updateAfterTurn("T001", "C001", "conv-fallback", "订单 90003 我要退款", "稍等", evicted);

        ConversationMemoryService.MemoryState state = service.getState("T001", "C001", "conv-fallback");
        assertThat(state.status()).isEqualTo("FALLBACK_TRUNCATED");
        assertThat(state.summary()).contains("较早对话已截断保留");
        assertThat(state.orderNo()).contains("90003");
        assertThat(service.usage("T001", "C001", "conv-fallback").promptTokens()).isZero();
    }

    @Test
    @DisplayName("故障开关强制降级截断，且删除后继续对话不会复活旧摘要或旧槽位")
    void summaryFaultAndDeleteDoNotResurrectOldMemory() throws Exception {
        service.processToolResult("T001", "C001", "conv-delete", ToolName.QUERY_ORDER_DETAIL, ToolStatus.OK,
                orderDetail("90001", "PAID"));
        service.setSummaryFault("T001", "C001", "conv-delete", true);
        service.updateAfterTurn("T001", "C001", "conv-delete", "订单 90001 的问题", "请稍等", List.of());
        ConversationMemoryService.MemoryState faulted = service.getState("T001", "C001", "conv-delete");
        assertThat(faulted.status()).isEqualTo("FALLBACK_TRUNCATED");
        assertThat(faulted.orderNo()).contains("90001");

        AtomicReference<String> auditBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/audit", exchange -> {
            auditBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "internal",
                    Duration.ofSeconds(1), Duration.ofSeconds(1)));
            when(sessionStore.load("T001", "C001", "conv-delete"))
                    .thenReturn(new SessionStore.Session("conv-delete",
                            new ArrayList<>(List.of(new SessionStore.Turn("user", "订单 90001 的问题"))),
                            null, new LinkedHashMap<>(), 0, null, List.of()));
            TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-delete",
                    UserRole.AGENT, "agent-1", "agent"));

            ConversationMemoryService.MemoryState deleted =
                    service.deleteSummary("T001", "C001", "conv-delete");

            assertThat(deleted.deleted()).isTrue();
            assertThat(deleted.summary()).isEmpty();
            assertThat(deleted.slots()).isEmpty();
            assertThat(auditBody.get()).contains("\"action\":\"summary.delete\"")
                    .contains("conversation=conv-delete").contains("result=DELETED");
            assertThat(auditBody.get()).doesNotContain("较早对话").doesNotContain("90001");

            service.updateAfterTurn("T001", "C001", "conv-delete", "删除后继续咨询", "好的", List.of());
            ConversationMemoryService.MemoryState after = service.getState("T001", "C001", "conv-delete");
            assertThat(after.deleted()).isFalse();
            assertThat(after.orderNo()).isEmpty();
            assertThat(after.summary()).doesNotContain("较早对话：买家咨询订单 90001");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("长工具结果只回关键字段，原文进检查点并支持关键词/分页回读")
    void longToolResultIsTruncatedAndReadableFromCheckpoint() {
        String longDetail = "内部长日志-" + "x".repeat(240);
        String json = "{\"status\":\"OK\",\"message\":\"ok\",\"payload\":{\"orderNo\":\"90001\","
                + "\"status\":\"PAID\",\"amountFen\":19900,\"longDetail\":\"" + longDetail + "\"}}";

        ConversationMemoryService.ToolOutput output = service.processToolResult(
                "T001", "C001", "conv-cp", ToolName.QUERY_ORDER_DETAIL, ToolStatus.OK, json);

        assertThat(output.truncated()).isTrue();
        assertThat(output.checkpointId()).isNotBlank();
        assertThat(output.modelJson()).contains("\"truncated\":true")
                .contains("\"orderNo\":\"90001\"").doesNotContain(longDetail);
        ConversationMemoryService.CheckpointPage page =
                service.checkpoints("T001", "C001", "conv-cp", "内部长日志", 0, 10);
        assertThat(page.total()).isEqualTo(1);
        assertThat(service.checkpoint("T001", "C001", "conv-cp", output.checkpointId()))
                .get().extracting(ConversationMemoryService.Checkpoint::payload).asString().contains(longDetail);
        assertThat(service.checkpoints("T002", "C001", "conv-cp", "", 0, 10).total()).isZero();
    }

    private static String orderDetail(String orderNo, String status) {
        return "{\"status\":\"OK\",\"message\":\"ok\",\"payload\":{\"orderNo\":\"" + orderNo
                + "\",\"status\":\"" + status + "\",\"amountFen\":19900,"
                + "\"address\":{\"province\":\"浙江省\",\"city\":\"杭州市\",\"district\":\"西湖区\","
                + "\"detailAddress\":\"文三路1号\",\"receiverPhone\":\"13800001234\"}}}";
    }
}

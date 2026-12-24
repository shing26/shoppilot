package com.shoppilot.gateway.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.channel.ChannelConversationStore;
import com.shoppilot.gateway.channel.ChannelInboxEventBus;
import com.shoppilot.gateway.channel.FeishuReplySender;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.web.ChannelInboxController;
import com.shoppilot.tool.identity.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AC-COPILOT-1：三路径审计、自动发送不存在负向用例、跨租户隔离与接管降级。 */
class CopilotControllerTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> redisStore = new HashMap<>();
    private ChannelConversationStore store;
    private FeishuReplySender replySender;
    private CopilotDraftService copilot;
    private CopilotAudit audit;
    private MockMvc mvc;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> redisStore.get(call.getArgument(0)));
        doAnswer(call -> {
            redisStore.put(call.getArgument(0), call.getArgument(1));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);
        store = new ChannelConversationStore(redis, mapper);
        replySender = mock(FeishuReplySender.class);
        copilot = mock(CopilotDraftService.class);
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:1", "internal", Duration.ofSeconds(1), Duration.ofSeconds(1)));
        audit = mock(CopilotAudit.class);
        mvc = MockMvcBuilders.standaloneSetup(
                new ChannelInboxController(store, mock(ChannelInboxEventBus.class),
                        replySender, copilot, audit)).build();
        RequestTrace.start();
        signIn("T001", "C001", "agent-1");
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        RequestTrace.clear();
    }

    private void signIn(String tenantId, String customerId, String actor) {
        TenantContext.set(new TenantContext.Identity(tenantId, customerId, "conv-1",
                UserRole.AGENT, actor));
    }

    private void seedConversation(String tenantId, String channel, String id) throws Exception {
        redisStore.put("shoppilot:channel-inbox:" + tenantId + ":" + id, mapper.writeValueAsString(
                new ChannelConversationStore.Conversation(id, channel, tenantId, "C001", "BOT",
                        null, 0, List.of(new ChannelConversationStore.Message("user", "订单 90001 什么状态",
                        "2026-12-24T00:00:00Z")), "订单 90001 什么状态", "2026-12-24T00:00:00Z", null)));
    }

    private static CopilotDraftService.Suggestion draft() {
        return new CopilotDraftService.Suggestion("买家咨询订单", Map.of(),
                "您好，订单 90001 当前运输中", "draft-1",
                List.of(new CopilotDraftService.Citation("POLICY", "R-1", "标题", "policy.md",
                        "", "", "", "HybridRetriever")), false, "");
    }

    @Test
    @DisplayName("接管生成草稿与引用，feishu 会话也不发送草稿正文，仅既有接管通知")
    void takeoverReturnsDraftWithoutSendingDraft() throws Exception {
        seedConversation("T001", "feishu", "feishu:chat:seed-1");
        when(copilot.generate(eq("T001"), eq("C001"), eq("feishu:chat:seed-1"), any()))
                .thenReturn(draft());

        mvc.perform(post("/api/v1/support/ops/channel-conversations/feishu:chat:seed-1/takeover"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.copilot.draft").value("您好，订单 90001 当前运输中"))
                .andExpect(jsonPath("$.copilot.draftId").value("draft-1"))
                .andExpect(jsonPath("$.copilot.citations[0].ruleId").value("R-1"))
                .andExpect(jsonPath("$.copilot.citations[0].doc").value("policy.md"));

        verify(replySender).send(eq("seed-1"), anyString());
        verify(replySender, never()).send(eq("seed-1"), eq("您好，订单 90001 当前运输中"));
    }

    @Test
    @DisplayName("降级时接管仍成功，返回无草稿与降级原因")
    void takeoverStillSucceedsWhenDegraded() throws Exception {
        seedConversation("T001", "web", "web:seed-degraded");
        when(copilot.generate(eq("T001"), eq("C001"), eq("web:seed-degraded"), any()))
                .thenReturn(CopilotDraftService.Suggestion.degraded("摘要", Map.of(), "COPILOT_TIMEOUT"));

        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-degraded/takeover"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.copilot.degraded").value(true))
                .andExpect(jsonPath("$.copilot.degradedReason").value("COPILOT_TIMEOUT"))
                .andExpect(jsonPath("$.copilot.draft").value(""))
                .andExpect(jsonPath("$.copilot.draftId").value(""));
        verify(replySender, never()).send(anyString(), anyString());
    }

    @Test
    @DisplayName("采纳与修改分别记脱敏审计，拒绝走独立端点，正文不进审计详情")
    void auditThreePaths() throws Exception {
        seedConversation("T001", "web", "web:seed-audit");
        when(copilot.generate(eq("T001"), eq("C001"), eq("web:seed-audit"), any()))
                .thenReturn(draft());
        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-audit/takeover"))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-audit/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"您好，订单 90001 当前运输中\",\"draftId\":\"draft-1\","
                                + "\"draftText\":\"您好，订单 90001 当前运输中\",\"citationCount\":1}"))
                .andExpect(status().isOk());
        verify(audit).publish(eq("T001"), eq("web:seed-audit"), eq("draft-1"),
                eq(CopilotAudit.ADOPTED), eq(1));

        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-audit/reply")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"人工改写的回复内容\",\"draftId\":\"draft-1\","
                                + "\"draftText\":\"您好，订单 90001 当前运输中\",\"citationCount\":1}"))
                .andExpect(status().isOk());
        verify(audit).publish(eq("T001"), eq("web:seed-audit"), eq("draft-1"),
                eq(CopilotAudit.MODIFIED), eq(1));

        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-audit/reject-draft")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"draftId\":\"draft-1\",\"citationCount\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value(CopilotAudit.REJECTED));
        verify(audit).publish(eq("T001"), eq("web:seed-audit"), eq("draft-1"),
                eq(CopilotAudit.REJECTED), eq(1));
        verify(replySender, never()).send(anyString(), anyString());
    }

    @Test
    @DisplayName("跨租户接管、草稿读取、拒绝与回复均返回 404")
    void crossTenantIsolation() throws Exception {
        seedConversation("T001", "web", "web:seed-isolation");
        signIn("T002", "C200", "agent-2");

        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-isolation/takeover"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-isolation/reject-draft")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"draftId\":\"draft-1\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/v1/support/ops/channel-conversations/web:seed-isolation/reply")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"hello\"}"))
                .andExpect(status().isNotFound());
        verify(copilot, never()).generate(anyString(), anyString(), anyString(), any());
        verify(audit, never()).publish(anyString(), anyString(), anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    @DisplayName("审计写入只含脱敏字段，不含回复正文或 PII")
    void auditPayloadIsRedacted() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> captured = new java.util.concurrent.atomic.AtomicReference<>();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/audit", exchange -> {
            captured.set(new String(exchange.getRequestBody().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
            byte[] response = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            GatewayProperties properties = mock(GatewayProperties.class);
            when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "internal",
                    Duration.ofSeconds(1), Duration.ofSeconds(1)));
            CopilotAudit redactedAudit = new CopilotAudit(mapper, properties, HttpClient.newHttpClient());
            redactedAudit.publish("T001", "web:seed-redacted", "draft-9", CopilotAudit.ADOPTED, 2);
            String detail = captured.get();
            assertThat(detail).contains("copilot.draft.adopted", "draft-9", "citationCount=2", "conversation=web:seed-redacted");
            assertThat(detail).doesNotContain("您好", "13800138000", "上海市");
        } finally {
            server.stop(0);
        }
    }
}

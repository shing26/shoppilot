package com.shoppilot.gateway.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.TenantDomainRegistry;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.knowledge.HybridRetriever;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.gateway.memory.ConversationMemoryService;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.view.ToolStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AC-COPILOT-1：草稿生成、引用出处、降级与事实边界。 */
class CopilotDraftServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, String> redisStore = new HashMap<>();
    private ConversationMemoryService memory;
    private HybridRetriever retriever;
    private BizMockClient bizMockClient;
    private LlmGateway llm;
    private CopilotProperties copilotProperties;
    private CopilotDraftService service;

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
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.llm()).thenReturn(new GatewayProperties.Llm(
                "local", "http://127.0.0.1:1", "", "test-model", 0.0,
                Duration.ofSeconds(1), Duration.ofSeconds(1), 100000,
                "", "", Duration.ofSeconds(1), Duration.ofSeconds(1), 0,
                "", "", ""));
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:1", "internal", Duration.ofSeconds(1), Duration.ofSeconds(1)));
        memory = new ConversationMemoryService(redis, mapper, properties, llm,
                java.net.http.HttpClient.newHttpClient(), null);
        retriever = mock(HybridRetriever.class);
        bizMockClient = mock(BizMockClient.class);
        llm = mock(LlmGateway.class);
        TenantDomainRegistry domains = mock(TenantDomainRegistry.class);
        when(domains.resolve("T001")).thenReturn(Domain.ECOMMERCE);
        copilotProperties = new CopilotProperties(true, Duration.ofSeconds(3));
        service = new CopilotDraftService(memory, retriever, bizMockClient, llm, domains,
                copilotProperties, mapper);
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-1",
                UserRole.AGENT, "agent-1"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private static List<CopilotDraftService.ChannelMessage> messages() {
        return List.of(new CopilotDraftService.ChannelMessage("user", "订单 90001 现在什么状态"));
    }

    @Test
    @DisplayName("草稿携带政策条款与订单事实出处，复用 AC-MEM-1 摘要与槽位")
    void generatesDraftWithCitations() throws Exception {
        Map<String, ConversationMemoryService.Slot> slots = new LinkedHashMap<>();
        slots.put("orderNo", new ConversationMemoryService.Slot("90001", "business_query", true));
        redisStore.put("shoppilot:memory:T001:C001:conv-1", mapper.writeValueAsString(
                new ConversationMemoryService.MemoryState("conv-1", "买家咨询订单 90001 状态",
                        slots, "ACTIVE", false, "2026-12-24T00:00:00Z")));
        HybridRetriever.Retrieved rule = new HybridRetriever.Retrieved("R-ORDER-1", 0.02, 1, 1,
                "SHOP", "订单状态说明", "售后政策 > 订单状态", "policy.md", "已发货订单可查询物流");
        when(retriever.retrieve(eq("订单 90001 现在什么状态"), eq("T001"), eq(Domain.ECOMMERCE), isNull()))
                .thenReturn(new HybridRetriever.Result(List.of(rule), 1, 1, 7, false));
        when(bizMockClient.call(eq(ToolName.QUERY_ORDER_DETAIL), any(), isNull()))
                .thenAnswer(call -> {
                    // 订单工具依赖 TenantContext；异步草稿线程必须继承请求身份。
                    assertThat(TenantContext.present()).isTrue();
                    assertThat(TenantContext.current().tenantId()).isEqualTo("T001");
                    return new BizMockClient.Outcome(ToolStatus.OK,
                            "{\"payload\":{\"orderNo\":\"90001\",\"status\":\"SHIPPED\",\"amountFen\":\"12000\"}}",
                            false);
                });
        when(llm.complete(any())).thenReturn(LlmTypes.Reply.text("您好，订单 90001 当前显示运输中，可继续关注物流更新。"));

        CopilotDraftService.Suggestion suggestion = service.generate("T001", "C001", "conv-1", messages());

        assertThat(suggestion.degraded()).isFalse();
        assertThat(suggestion.draftId()).startsWith("draft-");
        assertThat(suggestion.summary()).isEqualTo("买家咨询订单 90001 状态");
        assertThat(suggestion.slots()).containsKey("orderNo");
        assertThat(suggestion.citations()).hasSize(3);
        assertThat(suggestion.citations().get(0).kind()).isEqualTo("POLICY");
        assertThat(suggestion.citations().get(0).ruleId()).isEqualTo("R-ORDER-1");
        assertThat(suggestion.citations().get(0).heading()).isEqualTo("售后政策 > 订单状态");
        assertThat(suggestion.citations().get(0).doc()).isEqualTo("policy.md");
        assertThat(suggestion.citations().get(0).source()).isEqualTo("HybridRetriever");
        assertThat(suggestion.citations().get(1).kind()).isEqualTo("ORDER_FACT");
        assertThat(suggestion.citations().get(1).orderNo()).isEqualTo("90001");
        assertThat(suggestion.citations().get(1).field()).isEqualTo("status");
        assertThat(suggestion.citations().get(1).source()).isEqualTo("queryOrderDetail");
        verify(retriever).retrieve(any(), eq("T001"), any(), isNull());
    }

    @Test
    @DisplayName("模型超时降级为无草稿与原因，不产出假草稿")
    void degradesOnTimeout() {
        copilotProperties = new CopilotProperties(true, Duration.ofMillis(10));
        service = new CopilotDraftService(memory, retriever, bizMockClient, llm,
                mock(TenantDomainRegistry.class), copilotProperties, mapper);
        when(retriever.retrieve(any(), any(), any(), any()))
                .thenReturn(HybridRetriever.Result.unavailable(1));
        when(llm.complete(any())).thenAnswer(call -> {
            Thread.sleep(200);
            return LlmTypes.Reply.text("不应出现");
        });

        CopilotDraftService.Suggestion suggestion = service.generate("T001", "C001", "conv-1", messages());

        assertThat(suggestion.degraded()).isTrue();
        assertThat(suggestion.degradedReason()).isNotEmpty();
        assertThat(suggestion.draft()).isEmpty();
        assertThat(suggestion.draftId()).isEmpty();
        assertThat(suggestion.citations()).isEmpty();
    }

    @Test
    @DisplayName("模型正文泄露内部工具标识时整段丢弃，不产出草稿")
    void rejectsInternalIdentifiers() {
        when(retriever.retrieve(any(), any(), any(), any()))
                .thenReturn(HybridRetriever.Result.unavailable(1));
        when(llm.complete(any())).thenReturn(LlmTypes.Reply.text("请调用 applyRefund 工具办理"));

        CopilotDraftService.Suggestion suggestion = service.generate("T001", "C001", "conv-1", messages());

        assertThat(suggestion.degraded()).isTrue();
        assertThat(suggestion.degradedReason()).isEqualTo("COPILOT_EMPTY_DRAFT");
        assertThat(suggestion.draft()).isEmpty();
    }
}

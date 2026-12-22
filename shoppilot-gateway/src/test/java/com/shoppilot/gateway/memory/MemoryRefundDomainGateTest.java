package com.shoppilot.gateway.memory;

import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.agent.EventSink;
import com.shoppilot.gateway.agent.FallbackReason;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.agent.IdempotencyService;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.agent.SessionStore;
import com.shoppilot.gateway.agent.ToolDispatcher;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.cache.SingleFlight;
import com.shoppilot.gateway.cache.WriteBackPolicy;
import com.shoppilot.gateway.cache.WriteBackPool;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.TenantDomainRegistry;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.knowledge.HybridRetriever;
import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.gateway.sentiment.Emotion;
import com.shoppilot.gateway.sentiment.SentimentGate;
import com.shoppilot.gateway.store.StoreProfileProperties;
import com.shoppilot.gateway.store.StoreProfileService;
import com.shoppilot.gateway.style.StyleService;
import com.shoppilot.gateway.triage.TriageEngine;
import com.shoppilot.gateway.triage.TriageResult;
import com.shoppilot.tool.Intent;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.view.ToolStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AC-MEM-1 记忆退款捷径的行业门回归（F3）与 AC-MEM-1 原退款用例（从 PlanExecutionTest 迁入）。
 */
class MemoryRefundDomainGateTest {

    private static final String CONVERSATION = "conv-memory-refund-1";

    private SimpleMeterRegistry registry;
    private LlmGateway llm;
    private BizMockClient bizMock;
    private FallbackService fallback;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        RequestTrace.start();
        TenantContext.Identity identity = new TenantContext.Identity("T001", "C001", CONVERSATION);
        RequestTrace.bind(identity);
        TenantContext.set(identity);
        llm = mock(LlmGateway.class);
        bizMock = mock(BizMockClient.class);
        fallback = mock(FallbackService.class);
        when(fallback.escalate(any(FallbackReason.class), anyString(), anyString()))
                .thenReturn(Optional.empty());
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        RequestTrace.clear();
    }

    @Test
    @DisplayName("AC-MEM-1：启用会话记忆时显式退款由网关派发 applyRefund，仍停在 PENDING_APPROVAL")
    void memoryEnabledExplicitRefundDispatchesThroughApprovalGate() {
        ConversationMemoryService memory = memoryWithOrder("90001");
        when(memory.processToolResult(anyString(), anyString(), anyString(), any(), any(), anyString()))
                .thenAnswer(call -> new ConversationMemoryService.ToolOutput(call.getArgument(5), null, false));
        when(bizMock.call(eq(ToolName.APPLY_REFUND), anyMap(), any()))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.PENDING_APPROVAL,
                        "{\"status\":\"PENDING_APPROVAL\",\"payload\":{\"orderNo\":\"90001\","
                                + "\"refundId\":\"RF-1\",\"status\":\"PENDING_REVIEW\"}}", false));

        AgentResult result = machine(Domain.ECOMMERCE, Intent.ACTION_REFUND, memory)
                .run("订单 90001 我要申请退款，商品有质量问题", null, EventSink.NOOP);

        ArgumentCaptor<Map<String, Object>> refundArgs = ArgumentCaptor.forClass(Map.class);
        verify(bizMock).call(eq(ToolName.APPLY_REFUND), refundArgs.capture(), any());
        assertEquals("90001", refundArgs.getValue().get("orderNo"));
        verify(llm, never()).complete(any());
        assertNull(result.fallbackReason());
        assertTrue(result.answer().contains("人工审核"));
        assertTrue(result.answer().contains("支付渠道"));
        assertEquals("PENDING_APPROVAL", result.plan().get(0).status());
    }

    @Test
    @DisplayName("F3：非电商 Domain 即使记忆有订单号，也不得走记忆退款捷径派发 applyRefund")
    void hotelMemoryRefundShortcutDoesNotDispatchApplyRefund() {
        ConversationMemoryService memory = memoryWithOrder("90001");
        when(llm.complete(any())).thenReturn(LlmTypes.Reply.text("酒店订单不适用电商退款工具。"));
        ArgumentCaptor<LlmTypes.Request> requests = ArgumentCaptor.forClass(LlmTypes.Request.class);

        AgentResult result = machine(Domain.HOTEL, Intent.ACTION_REFUND, memory)
                .run("订单 90001 我要申请退款，商品有质量问题", null, EventSink.NOOP);

        verify(bizMock, never()).call(eq(ToolName.APPLY_REFUND), anyMap(), any());
        verify(llm, atLeastOnce()).complete(requests.capture());
        assertTrue(requests.getAllValues().stream().allMatch(request -> request.tools().isEmpty()));
        assertNull(result.fallbackReason());
    }

    @Test
    @DisplayName("F3：非电商 Domain 不得靠记忆把未知意图补判为 ACTION_REFUND")
    void hotelDoesNotInferRefundIntentFromMemory() {
        ConversationMemoryService memory = memoryWithOrder("90001");
        when(llm.complete(any())).thenReturn(LlmTypes.Reply.text("酒店场景不支持该退款操作。"));
        ArgumentCaptor<LlmTypes.Request> requests = ArgumentCaptor.forClass(LlmTypes.Request.class);

        AgentResult result = machine(Domain.HOTEL, Intent.UNKNOWN, memory)
                .run("订单 90001 我要申请退款", null, EventSink.NOOP);

        assertEquals(Intent.UNKNOWN, result.intent());
        verify(bizMock, never()).call(eq(ToolName.APPLY_REFUND), anyMap(), any());
        verify(llm, atLeastOnce()).complete(requests.capture());
        assertTrue(requests.getAllValues().stream().allMatch(request -> request.tools().isEmpty()));
        assertFalse(result.toolUsed());
    }

    private ConversationMemoryService memoryWithOrder(String orderNo) {
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        when(memory.orderNo(anyString(), anyString(), anyString())).thenReturn(Optional.of(orderNo));
        when(memory.promptReference(anyString(), anyString(), anyString())).thenReturn("");
        when(memory.updateAfterTurn(anyString(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenReturn(new ConversationMemoryService.MemoryUpdate(0, 0));
        return memory;
    }

    private AgentStateMachine machine(Domain domain, Intent intent, ConversationMemoryService memory) {
        TriageEngine triage = mock(TriageEngine.class);
        TriageResult result = intent == Intent.UNKNOWN
                ? TriageResult.undecided()
                : TriageResult.dynamic(intent, "T1", false);
        when(triage.triage(anyString(), any(), any())).thenReturn(new TriageEngine.Outcome(result, null));
        KbEpoch epoch = mock(KbEpoch.class);
        when(epoch.current()).thenReturn(7L);
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(anyString(), anyString(), any(), any()))
                .thenReturn(HybridRetriever.Result.unavailable(7L));
        WriteBackPolicy policy = mock(WriteBackPolicy.class);
        when(policy.evaluate(any())).thenReturn(new WriteBackPolicy.Verdict(false, "memory-domain-test"));
        SessionStore store = mock(SessionStore.class);
        when(store.load(anyString(), anyString(), anyString()))
                .thenReturn(SessionStore.Session.empty(CONVERSATION));
        when(store.appendTurn(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        SentimentGate gate = mock(SentimentGate.class);
        when(gate.evaluate(any())).thenReturn(new SentimentGate.Verdict(Emotion.CALM, 0.9d, false, "llm"));
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.agent()).thenReturn(new GatewayProperties.Agent(4, 2, Duration.ofMinutes(30), 4));
        when(properties.llm()).thenReturn(new GatewayProperties.Llm("dev", "http://127.0.0.1:1", "k", "qwen-plus",
                0.0d, Duration.ofSeconds(5), Duration.ofSeconds(5), 0L, null, null, null, null, 1024, "", "", ""));
        return new AgentStateMachine(triage, mock(CacheService.class), mock(SingleFlight.class), policy, epoch,
                domains(domain),
                retriever, llm, new ToolDispatcher(bizMock, idempotencyStub(), registry), store,
                fallback, properties, mock(WriteBackPool.class), new PromptCatalog(), gate,
                new StyleService(), new StoreProfileService(new StoreProfileProperties(Map.of())),
                registry, memory);
    }

    private static TenantDomainRegistry domains(Domain domain) {
        TenantDomainRegistry domains = mock(TenantDomainRegistry.class);
        when(domains.resolve(anyString())).thenReturn(domain);
        return domains;
    }

    private static IdempotencyService idempotencyStub() {
        IdempotencyService idempotency = mock(IdempotencyService.class);
        when(idempotency.begin(any(), any(), any(), any(), any(), any()))
                .thenReturn(new IdempotencyService.Guard(false, false, null, "memory-domain-test", null, null, null));
        return idempotency;
    }
}

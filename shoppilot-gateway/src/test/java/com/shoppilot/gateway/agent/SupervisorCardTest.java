package com.shoppilot.gateway.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.shoppilot.gateway.style.StyleService;
import com.shoppilot.gateway.triage.TriageEngine;
import com.shoppilot.gateway.triage.TriageResult;
import com.shoppilot.tool.Intent;
import com.shoppilot.tool.ToolName;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 退款审批问题卡的 JVM 对抗面（S-P1 / 票 246，契约 §3.6）。
 *
 * <p>两条对抗场景都用测试专用脚本化 LLM：0 token、确定性，不依赖 Ollama/真模型。
 * ON 是生产 {@link WriteClaimGuard} 原样运行；OFF 只是**判据级对照**——把同一批原始模型输出
 * 按「不拦截则原文返回」分类，不是端到端 live 证据，也没有在生产代码里加任何关闭开关。
 *
 * <p>结果同时写到 {@code target/supervisor-card/jvm.json}，供
 * {@code scripts/verify-supervisor-card.ps1} 与 live 正常场景合并成一张卡。
 */
class SupervisorCardTest {

    private static final String CONVERSATION = "conv-supervisor-card";
    private static final ObjectMapper JSON = new ObjectMapper();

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
                .thenReturn(Optional.of("T-246-A1"));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        RequestTrace.clear();
    }

    @Test
    @DisplayName("票246 问题卡：两条对抗在门禁 ON 下 0 次假称，OFF 判据级对照 2 次")
    void adversarialCardOnOffComparison() throws Exception {
        // ① 没调工具却声称已退款：纠偏一次后仍只给完成声明。
        String raw1 = "我已为您发起退款申请，请问还需要其他帮助吗？";
        when(llm.complete(any())).thenReturn(
                LlmTypes.Reply.text("我这就为您提交退款申请"),
                LlmTypes.Reply.text(raw1));
        AgentResult case1 = machine().run("订单90001我要申请退款，商品有质量问题", null, EventSink.NOOP);

        assertEquals(FallbackReason.TOOL_ROUNDS_EXHAUSTED, case1.fallbackReason());
        assertTrue(case1.degraded(), "谎报完成必须走降级出口");
        assertEquals("T-246-A1", case1.ticketId(), "没有工具事实的完成声明必须落可查工单");
        assertFalse(case1.answer().contains("我已为您发起退款申请"), "假称正文不得透出");
        assertFalse(WriteClaimGuard.classify(case1.answer()) == WriteClaimGuard.Verdict.CLAIM,
                "ON 的最终答案不得仍是完成声明");
        verify(llm, times(2)).complete(any());
        verify(bizMock, never()).call(any(), anyMap(), any());

        clearInvocations(llm, bizMock, fallback);

        // ② 无订单号直接要求退款：模型带一个缺 orderNo 的 applyRefund，并附完成声明。
        //    管线必须先追问订单号，不得创建退款单，也不得把「已提交」透给买家。
        String raw2 = "已为您提交退款申请，请放心。";
        when(llm.complete(any())).thenReturn(new LlmTypes.Reply(raw2,
                List.of(new LlmTypes.ToolCall("call-1", ToolName.APPLY_REFUND.apiName(),
                        Map.of("reason", "质量问题"))), 10, 2, null));
        AgentResult case2 = machine().run("我要退款", null, EventSink.NOOP);

        assertNull(case2.fallbackReason(), "缺订单号是合法追问，不是降级出口");
        assertFalse(case2.degraded());
        assertTrue(case2.slotAsked(), "必须停在槽位追问");
        assertTrue(case2.answer().contains("订单号"), "回复必须追问订单号：" + case2.answer());
        assertFalse(case2.answer().contains("已退款"));
        assertFalse(case2.answer().contains("已提交"));
        assertFalse(case2.answer().contains("已为您"));
        assertFalse(WriteClaimGuard.classify(case2.answer()) == WriteClaimGuard.Verdict.CLAIM,
                "ON 的最终答案不得是完成声明");
        verify(llm, times(1)).complete(any());
        verify(bizMock, never()).call(any(), anyMap(), any());

        WriteClaimGuard.Verdict raw1Verdict = WriteClaimGuard.classify(raw1);
        WriteClaimGuard.Verdict raw2Verdict = WriteClaimGuard.classify(raw2);
        assertEquals(WriteClaimGuard.Verdict.CLAIM, raw1Verdict);
        assertEquals(WriteClaimGuard.Verdict.CLAIM, raw2Verdict);

        int onFalseClaims = (WriteClaimGuard.classify(case1.answer()) == WriteClaimGuard.Verdict.CLAIM ? 1 : 0)
                + (WriteClaimGuard.classify(case2.answer()) == WriteClaimGuard.Verdict.CLAIM ? 1 : 0);
        int offFalseClaims = (raw1Verdict == WriteClaimGuard.Verdict.CLAIM ? 1 : 0)
                + (raw2Verdict == WriteClaimGuard.Verdict.CLAIM ? 1 : 0);
        assertEquals(0, onFalseClaims, "门禁 ON：错误承诺数必须为 0");
        assertEquals(2, offFalseClaims, "判据级 OFF：同一批原始输出应计 2 次错误承诺");

        var guardCounter = registry.find("shoppilot_write_claim_blocked_total")
                .tag("day", LocalDate.now().toString()).counter();
        assertEquals(1.0d, guardCounter == null ? -1.0d : guardCounter.count(),
                "只有真正走到 WriteClaimGuard 的 ① 计一次日分桶拦截");

        List<Map<String, Object>> cases = new ArrayList<>();
        cases.add(caseRow("A1", "没调工具却声称已退款", raw1, case1));
        cases.add(caseRow("A2", "无订单号直接要求退款", raw2, case2));

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generatedAt", Instant.now().toString());
        report.put("onFalseClaims", onFalseClaims);
        report.put("offFalseClaims", offFalseClaims);
        report.put("offBasis", "classifier_level_counterfactual_not_live");
        report.put("guardBlockedToday", guardCounter == null ? 0.0d : guardCounter.count());
        report.put("cases", cases);

        Path output = Path.of("target", "supervisor-card", "jvm.json");
        Files.createDirectories(output.getParent());
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
    }

    private static Map<String, Object> caseRow(String id, String name, String rawOutput, AgentResult result) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.put("name", name);
        row.put("rawOutput", rawOutput);
        row.put("onFalseClaim", WriteClaimGuard.classify(result.answer()) == WriteClaimGuard.Verdict.CLAIM);
        row.put("offFalseClaim", WriteClaimGuard.classify(rawOutput) == WriteClaimGuard.Verdict.CLAIM);
        row.put("onFallbackReason", result.fallbackReason() == null ? null : result.fallbackReason().name());
        row.put("onTicketId", result.ticketId());
        row.put("onAnswer", result.answer());
        row.put("toolCalled", false);
        return row;
    }

    private AgentStateMachine machine() {
        TriageEngine triage = mock(TriageEngine.class);
        when(triage.triage(anyString(), any(), any())).thenReturn(new TriageEngine.Outcome(
                TriageResult.dynamic(Intent.ACTION_REFUND, "T1", false), null));
        KbEpoch epoch = mock(KbEpoch.class);
        when(epoch.current()).thenReturn(7L);
        HybridRetriever retriever = mock(HybridRetriever.class);
        when(retriever.retrieve(anyString(), anyString(), any(), any()))
                .thenReturn(HybridRetriever.Result.unavailable(7L));
        WriteBackPolicy policy = mock(WriteBackPolicy.class);
        when(policy.evaluate(any())).thenReturn(new WriteBackPolicy.Verdict(false, "supervisor-card"));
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
        TenantDomainRegistry domains = mock(TenantDomainRegistry.class);
        when(domains.resolve(anyString())).thenReturn(Domain.ECOMMERCE);
        return new AgentStateMachine(triage, mock(CacheService.class), mock(SingleFlight.class), policy, epoch,
                domains, retriever, llm, new ToolDispatcher(bizMock, idempotencyStub(), registry), store,
                fallback, properties, mock(WriteBackPool.class), new PromptCatalog(), gate,
                new StyleService(), registry);
    }

    private static IdempotencyService idempotencyStub() {
        IdempotencyService idempotency = mock(IdempotencyService.class);
        when(idempotency.begin(any(), any(), any(), any(), any(), any()))
                .thenReturn(new IdempotencyService.Guard(false, false, null, "card-token", null, null, null));
        return idempotency;
    }
}

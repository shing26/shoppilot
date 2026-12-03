package com.shoppilot.gateway.agentrun;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.Intent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 快照白名单：只允许状态名、工具名、耗时、fallback、引用与 plan 文案。
 */
class AgentRunRecorderTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void clear() {
        TenantContext.clear();
        registry.close();
    }

    @Test
    @DisplayName("工具入参、trace detail、回答正文与 prompt 都不进入快照")
    void snapshotContainsNoSensitiveInputs() throws Exception {
        AtomicReference<Map<String, Object>> posted = new AtomicReference<>();
        AgentRunRecorder recorder = new AgentRunRecorder(mapper, registry,
                (snapshot, identity) -> posted.set(snapshot), Runnable::run);
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-1"));

        AgentResult result = resultWithSensitivePayloads();
        recorder.recordAsync("answer-1", result);

        String json = mapper.writeValueAsString(posted.get());
        assertThat(json).doesNotContain("SECRET-ORDER-90001", "SECRET-ADDRESS", "SECRET-PROMPT",
                "modelArgs", "arguments", "这是模型原始输出");
        assertThat(json).contains("\"answerId\":\"answer-1\"", "\"state\":\"TOOL_EXEC\"",
                "\"tool\":\"queryOrderDetail\"", "\"latencyMillis\":12",
                "\"fallbackReason\":\"TOOL_UNAVAILABLE\"", "\"ruleId\":\"POLICY-RETURN-01\"",
                "\"elapsedMillis\":9");
        assertThat(registry.get("shoppilot_agent_run_write_total").tag("result", "stored")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("异步写入使用调用线程捕获的身份，不依赖工作线程的 ThreadLocal")
    void writeUsesIdentityCapturedOnCallerThread() throws Exception {
        AtomicReference<TenantContext.Identity> seen = new AtomicReference<>();
        CountDownLatch written = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            AgentRunRecorder recorder = new AgentRunRecorder(mapper, registry, (snapshot, identity) -> {
                seen.set(identity);
                written.countDown();
            }, executor);
            TenantContext.Identity identity = new TenantContext.Identity("T001", "C001", "conv-3");
            TenantContext.set(identity);

            recorder.recordAsync("answer-3", resultWithSensitivePayloads());
            TenantContext.clear();

            assertThat(written.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(seen.get()).isEqualTo(identity);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("recordAsync 不等待下游写完成，回答链路不被慢写入拖住")
    void writeDoesNotBlockTheCaller() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch finished = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            AgentRunRecorder recorder = new AgentRunRecorder(mapper, registry, (snapshot, identity) -> {
                try {
                    entered.countDown();
                    release.await(2, TimeUnit.SECONDS);
                } finally {
                    finished.countDown();
                }
            }, executor);
            TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-4"));

            recorder.recordAsync("answer-4", resultWithSensitivePayloads());

            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(release.getCount()).isEqualTo(1);
        } finally {
            release.countDown();
            finished.await(2, TimeUnit.SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("Poster 抛错只记 failed 指标，不回抛给回答主链路")
    void posterFailureIsSwallowed() {
        AgentRunRecorder recorder = new AgentRunRecorder(mapper, registry, (snapshot, identity) -> {
            throw new IllegalStateException("biz-mock down");
        }, Runnable::run);
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-2"));

        assertThatCode(() -> recorder.recordAsync("answer-2", resultWithSensitivePayloads()))
                .doesNotThrowAnyException();
        assertThat(registry.get("shoppilot_agent_run_write_total").tag("result", "failed")
                .counter().count()).isEqualTo(1.0);
    }

    private static AgentResult resultWithSensitivePayloads() {
        return new AgentResult("这是模型原始输出", Intent.ACTION_ORDER, "T1", CacheService.Layer.NONE,
                List.of("POLICY-RETURN-01"),
                List.of(new AgentResult.TraceStep("INTAKE", 1_000L, "tenant=T001"),
                        new AgentResult.TraceStep("TOOL_EXEC", 1_009L,
                                "queryOrderDetail=OK modelArgs={\"orderNo\":\"SECRET-ORDER-90001\"}"),
                        new AgentResult.TraceStep("REPLY", 1_015L, "streaming")),
                com.shoppilot.gateway.agent.FallbackReason.TOOL_UNAVAILABLE, "T-9", false, 11, 7,
                true, true, "prompt-v1",
                List.of(new AgentResult.PlanStep("queryOrderDetail", "OK", 12L,
                        Map.of("orderNo", "SECRET-ORDER-90001",
                                "detailAddress", "SECRET-ADDRESS"), 1, false)),
                AgentResult.ContextComposition.NONE,
                List.of(new AgentResult.CitationDetail("POLICY-RETURN-01", "七天无理由", "退货政策")));
    }
}

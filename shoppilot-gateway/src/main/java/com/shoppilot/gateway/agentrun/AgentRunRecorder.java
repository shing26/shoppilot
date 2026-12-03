package com.shoppilot.gateway.agentrun;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * 回答完成后的 best-effort 轨迹留档（SP-2）。
 *
 * <p>快照只由白名单字段构造：状态名、工具名、耗时、fallback、引用与 plan 执行事实。
 * {@link AgentResult} 里的 {@code PlanStep.arguments} 与 {@code TraceStep.detail} 都不进入
 * 快照——后者在派出工具的分支里可能带 {@code modelArgs=...}。写入失败只记日志与指标，
 * 绝不回抛给同步响应或 SSE。
 */
@Component
public class AgentRunRecorder {

    private static final Logger log = LoggerFactory.getLogger(AgentRunRecorder.class);
    private static final String WRITE_METRIC = "shoppilot_agent_run_write_total";

    /** 测试缝：把快照送到哪里。生产实现走 HTTP。 */
    @FunctionalInterface
    public interface Poster {
        void post(Map<String, Object> snapshot, TenantContext.Identity identity) throws Exception;
    }

    private final ObjectMapper mapper;
    private final MeterRegistry registry;
    private final Poster poster;
    private final Executor executor;
    private final boolean enabled;

    public static AgentRunRecorder disabled() {
        return new AgentRunRecorder(new ObjectMapper(), null, (snapshot, identity) -> {
        }, Runnable::run, false);
    }

    @Autowired
    public AgentRunRecorder(ObjectMapper mapper, MeterRegistry registry, GatewayProperties properties,
                            HttpClient http) {
        this(mapper, registry, httpPoster(mapper, properties, http),
                Executors.newVirtualThreadPerTaskExecutor(), true);
    }

    AgentRunRecorder(ObjectMapper mapper, MeterRegistry registry, Poster poster, Executor executor) {
        this(mapper, registry, poster, executor, true);
    }

    private AgentRunRecorder(ObjectMapper mapper, MeterRegistry registry, Poster poster, Executor executor,
                             boolean enabled) {
        this.mapper = mapper;
        this.registry = registry;
        this.poster = poster;
        this.executor = executor;
        this.enabled = enabled;
    }

    /**
     * 立即返回；快照在工作线程写入。调用方必须已在请求线程 / 流式工作线程上设置
     * {@link TenantContext}，租户、买家、会话都从这里取，不从请求体取。
     */
    public void recordAsync(String answerId, AgentResult result) {
        if (!enabled || answerId == null || answerId.isBlank() || result == null) {
            return;
        }
        try {
            TenantContext.Identity identity = TenantContext.current();
            Map<String, Object> snapshot = snapshot(answerId, identity, result);
            executor.execute(() -> write(answerId, snapshot, identity));
        } catch (RuntimeException failure) {
            failed(answerId, failure);
        }
    }

    /** 快照构造单独暴露给单测：可以直接断言没有任何敏感字段漏进 JSON。 */
    public static Map<String, Object> snapshot(String answerId, TenantContext.Identity identity,
                                                AgentResult result) {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("answerId", answerId);
        snapshot.put("customerId", identity.customerId());
        snapshot.put("conversationId", identity.conversationId());
        snapshot.put("intent", result.intent() == null ? null : result.intent().name());
        snapshot.put("fallbackReason",
                result.fallbackReason() == null ? null : result.fallbackReason().name());
        snapshot.put("cacheLayer", result.cacheLayer() == null ? null : result.cacheLayer().name());
        snapshot.put("degraded", result.degraded());
        snapshot.put("promptVersion", result.promptVersion());
        snapshot.put("trace", traceOf(result.trace()));
        snapshot.put("plan", planOf(result.plan()));
        snapshot.put("citations", citationsOf(result.citationDetails(), result.citations()));
        return snapshot;
    }

    private static List<Map<String, Object>> traceOf(List<AgentResult.TraceStep> trace) {
        List<Map<String, Object>> steps = new ArrayList<>();
        if (trace == null) {
            return steps;
        }
        Long previous = null;
        for (AgentResult.TraceStep step : trace) {
            if (step == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("state", step.state());
            if (previous != null && step.atMillis() >= previous) {
                row.put("elapsedMillis", step.atMillis() - previous);
            } else {
                row.put("elapsedMillis", 0L);
            }
            previous = step.atMillis();
            steps.add(row);
        }
        return steps;
    }

    private static List<Map<String, Object>> planOf(List<AgentResult.PlanStep> plan) {
        List<Map<String, Object>> steps = new ArrayList<>();
        if (plan == null) {
            return steps;
        }
        for (AgentResult.PlanStep step : plan) {
            if (step == null) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tool", step.tool());
            row.put("status", step.status());
            row.put("latencyMillis", step.latencyMillis());
            row.put("attempt", step.attempt());
            row.put("reflection", step.reflection());
            // arguments 故意不落：参数可能含订单号、手机号、地址等业务输入。
            steps.add(row);
        }
        return steps;
    }

    private static List<Map<String, Object>> citationsOf(List<AgentResult.CitationDetail> details,
                                                          List<String> citations) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (details != null && !details.isEmpty()) {
            for (AgentResult.CitationDetail detail : details) {
                if (detail == null) {
                    continue;
                }
                rows.add(citation(detail.ruleId(), detail.heading(), detail.doc()));
            }
            return rows;
        }
        if (citations != null) {
            for (String ruleId : citations) {
                rows.add(citation(ruleId, "", ""));
            }
        }
        return rows;
    }

    private static Map<String, Object> citation(String ruleId, String heading, String doc) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ruleId", ruleId);
        row.put("heading", heading);
        row.put("doc", doc);
        return row;
    }

    private void write(String answerId, Map<String, Object> snapshot, TenantContext.Identity identity) {
        try {
            poster.post(snapshot, identity);
            counter("stored");
        } catch (Exception failure) {
            failed(answerId, failure);
        }
    }

    private void failed(String answerId, Exception failure) {
        counter("failed");
        log.warn("Agent Run 留档写入失败 answerId={}: {}", answerId, failure.getMessage());
    }

    private void counter(String result) {
        if (registry != null) {
            registry.counter(WRITE_METRIC, "result", result).increment();
        }
    }

    private static Poster httpPoster(ObjectMapper mapper, GatewayProperties properties, HttpClient http) {
        GatewayProperties.BizMock config = properties.bizmock();
        Duration timeout = config.readTimeout();
        return (snapshot, identity) -> {
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/api/agent-runs"))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken())
                    .header("X-Tenant-Id", identity.tenantId())
                    .header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId())
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(snapshot)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("biz-mock 返回 " + response.statusCode());
            }
        };
    }
}

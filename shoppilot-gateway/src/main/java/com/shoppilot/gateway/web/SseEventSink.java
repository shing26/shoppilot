package com.shoppilot.gateway.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentState;
import com.shoppilot.gateway.agent.EventSink;
import com.shoppilot.gateway.agent.FallbackReason;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.tool.Intent;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.view.ToolStatus;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 状态机出口到 SSE 帧的适配器：事件名与字段集合与 PLAN.md 的契约一一对应。
 *
 * <p>推送由状态转移驱动，不在业务代码里手写 send——这是自研状态机最实在的收益。
 * 客户端断开后 send 会抛异常，这里只记一次并静默丢弃后续帧，编排本身继续跑完以便写回缓存。
 */
public class SseEventSink implements EventSink {

    private static final Logger log = LoggerFactory.getLogger(SseEventSink.class);

    private final SseEmitter emitter;
    private final ObjectMapper mapper;
    private final String traceId;
    private final String promptVersion;
    private final String channel;
    private final Timer ttftTimer;
    private final long startedAtNanos;
    private final AtomicBoolean firstTokenSent = new AtomicBoolean();
    private volatile boolean clientGone;
    /** 风格档位由状态机在 INTAKE 内算出后回填（ADR 0038）；meta 之前必已被设置。 */
    private volatile String style;

    public SseEventSink(SseEmitter emitter, ObjectMapper mapper, String traceId, String promptVersion, String channel,
                        Timer ttftTimer, long startedAtNanos) {
        this.emitter = emitter;
        this.mapper = mapper;
        this.traceId = traceId;
        this.promptVersion = promptVersion;
        this.channel = channel;
        this.ttftTimer = ttftTimer;
        this.startedAtNanos = startedAtNanos;
    }

    @Override
    public void status(AgentState state, String detail) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", state.name());
        data.put("label", state.label());
        data.put("ts", System.currentTimeMillis());
        data.put("detail", detail == null ? "" : detail);
        send("status", data);
    }

    @Override
    public void style(String tier) {
        this.style = tier;
    }

    @Override
    public void plan(List<String> steps) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("steps", steps == null ? List.of() : steps);
        send("plan", data);
    }

    @Override
    public void meta(String conversationId, Intent intent, CacheService.Layer cacheLayer) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("conversationId", conversationId);
        data.put("traceId", traceId);
        data.put("intent", intent == null ? "" : intent.name());
        data.put("cacheHit", cacheLayer == CacheService.Layer.L1 || cacheLayer == CacheService.Layer.L2);
        data.put("cacheLayer", cacheLayer.name());
        // prompt 版本随 meta 走（ADR 0037 第 4 条）：旧客户端不读这个字段不受影响
        data.put("promptVersion", promptVersion == null ? "" : promptVersion);
        // 渠道随 meta 回显（ADR 0035）：渠道只是入站标签，回显供客户端与验收脚本归因
        data.put("channel", channel == null ? "" : channel);
        // 风格档位与 promptVersion 共同构成提示词形态归因（ADR 0038）
        data.put("style", style == null ? "" : style);
        send("meta", data);
    }

    @Override
    public void toolExecuting(ToolName tool, String label) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool == null ? "" : tool.apiName());
        data.put("label", label);
        send("tool_executing", data);
    }

    @Override
    public void duplicateSubmit(ToolName tool, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool == null ? "" : tool.apiName());
        data.put("message", message);
        send("duplicate_submit", data);
    }

    @Override
    public void toolResult(ToolName tool, ToolStatus status, String summary) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("tool", tool == null ? "" : tool.apiName());
        data.put("status", status == null ? "" : status.name());
        data.put("summary", summary);
        send("tool_result", data);
    }

    @Override
    public void slotAsk(String slot, String question) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("slot", slot);
        data.put("question", question);
        send("slot_ask", data);
    }

    @Override
    public void fallback(FallbackReason reason, String ticketId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason.name());
        if (ticketId != null) {
            data.put("ticketId", ticketId);
        }
        send("fallback", data);
    }

    @Override
    public void token(String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        if (firstTokenSent.compareAndSet(false, true)) {
            ttftTimer.record(System.nanoTime() - startedAtNanos, TimeUnit.NANOSECONDS);
        }
        sendRaw("token", quote(delta));
    }

    /**
     * done 事件由控制器在编排收尾时发出，字段见 PLAN.md。
     *
     * <p>{@code plan} 与 {@code context} 是 round19 票 48/49 加的**只增字段**（ADR 0044）：老客户端
     * 不读它们不受影响，与 {@code promptVersion} 当初加进 meta 同一形态。两处都做空值归一，避免
     * 客户端多一条判空分支——{@code plan} 是空数组、{@code context} 是零值对象，都不是 null。
     */
    public void done(String answerId, List<String> citations, List<AgentResult.CitationDetail> citationDetails,
                     int promptTokens, int completionTokens, List<AgentResult.PlanStep> plan,
                     AgentResult.ContextComposition context, boolean degraded) {
        done(answerId, citations, citationDetails, promptTokens, completionTokens, promptTokens, 0, 0,
                plan, context, degraded);
    }

    public void done(String answerId, List<String> citations, List<AgentResult.CitationDetail> citationDetails,
                     int promptTokens, int completionTokens, int chatPromptTokens, int memoryPromptTokens,
                     int memoryCompletionTokens, List<AgentResult.PlanStep> plan,
                     AgentResult.ContextComposition context, boolean degraded) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("promptTokens", promptTokens);
        usage.put("completionTokens", completionTokens);
        usage.put("chatPromptTokens", chatPromptTokens);
        usage.put("memoryPromptTokens", memoryPromptTokens);
        usage.put("memoryCompletionTokens", memoryCompletionTokens);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("answerId", answerId);
        data.put("citations", citations);
        // 引用详情（round33 / ADR 0067）：只增字段。citations 的字符串契约不动（反馈账本读它），
        // 买家端优先读这一份——它才带标题与出处。
        data.put("citationDetails", citationDetails == null ? List.of() : citationDetails);
        data.put("usage", usage);
        data.put("plan", plan == null ? List.of() : plan);
        data.put("context", context == null ? AgentResult.ContextComposition.NONE : context);
        // U8 票 237：只增字段。检索降级此前只在 trace 的 degraded= 行可见；
        // 客户端与验收脚本需要不看 trace 也能判断这一轮是否降级。
        data.put("degraded", degraded);
        send("done", data);
    }

    public boolean clientGone() {
        return clientGone;
    }

    /**
     * 编排抛出未预期异常时收尾用：如实告诉客户端这一轮中断了，不伪装成任何一种降级。
     * 客户端以"没收到 done 事件"判定失败。
     */
    public void aborted(String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("state", "ABORTED");
        data.put("label", "本轮中断");
        data.put("ts", System.currentTimeMillis());
        data.put("detail", message == null ? "" : message);
        send("status", data);
    }

    /** 被限流不是失败：仍走同一条 SSE 通道，客户端不需要为它准备第二套错误处理。 */
    public void rateLimited(long retryAfterMs, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("retryAfterMs", retryAfterMs);
        data.put("message", message);
        send("rate_limited", data);
    }

    private String quote(String delta) {
        try {
            return mapper.writeValueAsString(delta);
        } catch (JsonProcessingException failure) {
            return "\"\"";
        }
    }

    private void send(String event, Map<String, Object> data) {
        try {
            sendRaw(event, mapper.writeValueAsString(data));
        } catch (JsonProcessingException failure) {
            log.warn("事件 {} 序列化失败: {}", event, failure.getMessage());
        }
    }

    private void sendRaw(String event, String json) {
        if (clientGone) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().name(event).data(json));
        } catch (Exception disconnected) {
            clientGone = true;
            log.debug("SSE 客户端断开，停止推帧: {}", disconnected.getMessage());
        }
    }
}

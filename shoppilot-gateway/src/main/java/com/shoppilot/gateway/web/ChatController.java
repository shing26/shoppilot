package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.FallbackReason;
import com.shoppilot.gateway.agent.EventSink;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.agentrun.AgentRunRecorder;
import com.shoppilot.gateway.feedback.FeedbackService;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.channel.Channel;
import com.shoppilot.gateway.channel.ChannelContext;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.Intent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 对话入口：同步端点与 SSE 端点共用同一编排核心，只有输出适配不同。
 *
 * <p>压测的 QPS/TP99 走同步端点，SSE 单独测 500 并发长连接的 TTFT 与内存（ADR 0001 口径声明）。
 */
@RestController
@RequestMapping("/api/v1/support")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private static final long SSE_TIMEOUT_MILLIS = 60_000L;

    private final AgentStateMachine agent;
    private final ChatAdmission admission;
    private final PromptCatalog promptCatalog;
    private final FeedbackService feedbackService;
    private final AgentRunRecorder agentRuns;
    private final ObjectMapper mapper;
    private final ApiErrorWriter errors;
    private final Timer ttftTimer;
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();

    public ChatController(AgentStateMachine agent, ObjectMapper mapper, MeterRegistry registry,
                          PromptCatalog promptCatalog, FeedbackService feedbackService, ChatAdmission admission) {
        this(agent, mapper, registry, promptCatalog, feedbackService, admission, AgentRunRecorder.disabled());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ChatController(AgentStateMachine agent, ObjectMapper mapper, MeterRegistry registry,
                          PromptCatalog promptCatalog, FeedbackService feedbackService, ChatAdmission admission,
                          AgentRunRecorder agentRuns) {
        this.agent = agent;
        this.admission = admission;
        this.promptCatalog = promptCatalog;
        this.feedbackService = feedbackService;
        this.agentRuns = agentRuns;
        this.mapper = mapper;
        // 错误体沿用 ADR 0028 的唯一形状（code/message/traceId）；writer 无状态，从本控制器已注入的 mapper 构造。
        this.errors = new ApiErrorWriter(mapper);
        // TTFT 口径：服务端收到请求 -> 写出首个 token 帧，不含网络往返
        this.ttftTimer = Timer.builder("shoppilot_ttft_seconds")
                .description("服务端首字时延")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry);
    }

    @PostMapping("/chat")
    public ResponseEntity<ChatResponse> chat(@Valid @RequestBody ChatRequest request,
                                             HttpServletRequest servletRequest) {
        ChannelContext.set(Channel.WEB);
        try {
            ChatAdmission.Guard guard = admission.check(servletRequest, request.query());
            if (!guard.allowed()) {
                // AC7 / §3.3（owner D2 已接受）：目录不可达是依赖故障，必须回 503 + 理由码；
                // 429 会误导客户端/中间层自动重试。目录拒绝不建会话、不留工单、无 Retry-After。
                if (ChatAdmission.CATALOG_UNAVAILABLE.equals(guard.catalogRejection())) {
                    return catalogUnavailable();
                }
                // 其余拒绝（限流、tenant.not_active）维持既有 429 口径
                ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, guard.retryAfterMs() / 1000)));
                if (guard.ticketId() != null) {
                    builder.header("X-Fallback-Ticket", guard.ticketId());
                }
                return builder.build();
            }
            AgentResult result = agent.run(request.query(), request.idempotencyToken(), EventSink.NOOP);
            // 反馈账本（ADR 0039）：重问检测、negative 计数、点踩关联线索都在这一处更新，同步与流式同形
            TenantContext.Identity chatIdentity = TenantContext.current();
            feedbackService.noteAnswer(chatIdentity.conversationId(),
                    result.intent() == null ? null : result.intent().name(),
                    result.fallbackReason() == null ? null : result.fallbackReason().name(),
                    result.citations(), result.ticketId());
            // 链路号取自鉴权入口，不在这儿另起一个：REST 与流式共用一个来源，日志与响应体才认得回同一条链
            String traceId = RequestTrace.traceId();
            // 一行"这一单办完了"：四个坐标由日志模板带出来，按 traceId grep 才捞得到东西
            log.info("同步问答完成 intent={} cache={} degraded={}", result.intent(), result.cacheLayer(),
                    result.degraded());
            agentRuns.recordAsync(traceId, result);
            return ResponseEntity.ok(ChatResponse.of(traceId, result, Channel.WEB.label()));
        } finally {
            ChannelContext.clear();
        }
    }

    /**
     * AC7 / §3.3（owner D2 已接受）：目录不可达是依赖故障，回 503 + {@code tenant.catalog.unavailable}，
     * 不建会话/工单、不带 Retry-After。错误体走 ADR 0028 的唯一形状（{@code code}/{@code message}/{@code traceId}）。
     *
     * <p>返回类型仍是 {@code ResponseEntity<ChatResponse>}：成功路径的调用方按该类型取体；
     * 错误体只是同一把 {@link ApiErrorWriter} 写出的 JSON 字符串，与 {@code entityForAdvice} 的形参化同一手法。
     */
    @SuppressWarnings("unchecked")
    private ResponseEntity<ChatResponse> catalogUnavailable() {
        return (ResponseEntity<ChatResponse>) (ResponseEntity<?>) errors.entity(
                HttpStatus.SERVICE_UNAVAILABLE.value(), ChatAdmission.CATALOG_UNAVAILABLE,
                "店铺目录暂时不可用，请稍后再试");
    }

    // Content-Type 必须带 charset：SSE 语义上恒为 UTF-8，但 SseEmitter.extendResponse
    // 只在响应头未设置时才写 text/event-stream，produces 里的 charset 到不了响应头
    // （实测 produces 声明了 charset 头上仍然没有）——中文 Windows 上按区域嗅探的
    // 客户端（Chromium CDP、旧代理）会按 GBK 解码再重编码，帧里中文变成双重编码乱码。
    // 2026-10-11 由展示面采集实测定位
    @PostMapping(value = "/chat/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8")
    public SseEmitter stream(@Valid @RequestBody ChatRequest request, HttpServletRequest servletRequest,
            HttpServletResponse servletResponse) {
        servletResponse.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8");
        ChannelContext.set(Channel.WEB);
        // 身份必须在请求线程上取出后带进工作线程：ThreadLocal 不会跟着任务跑
        TenantContext.Identity identity = TenantContext.current();
        String traceId = RequestTrace.traceId();
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MILLIS);
        SseEventSink sink = new SseEventSink(emitter, mapper, traceId, promptCatalog.version(), Channel.WEB.label(),
                ttftTimer, System.nanoTime());
        emitter.onTimeout(emitter::complete);

        ChatAdmission.Guard guard = admission.check(servletRequest, request.query());
        if (!guard.allowed()) {
            if (guard.catalogRejected()) {
                // 目录拒绝时 decision() 为 null：先判 catalogRejected() 再取 decision，
                // 不把限流文案冒充目录拒绝，也不建会话/工单。
                servletResponse.setStatus(ChatAdmission.CATALOG_UNAVAILABLE.equals(guard.catalogRejection())
                        ? HttpStatus.SERVICE_UNAVAILABLE.value()
                        : HttpStatus.TOO_MANY_REQUESTS.value());
                emitter.complete();
                ChannelContext.clear();
                return emitter;
            }
            // 被限流的用户看到的仍是同一条通道里的正常提示，而不是裸 429
            sink.meta(identity.conversationId(), null, CacheService.Layer.NONE);
            // 降级必须留可查证的痕迹，否则"转人工"只是话术
            sink.fallback(FallbackReason.RATE_LIMITED, guard.ticketId());
            sink.rateLimited(guard.retryAfterMs(),
                    "当前咨询人数较多，请稍后再试。（限流维度：" + guard.decision().dimension() + "）");
            emitter.complete();
            ChannelContext.clear();
            return emitter;
        }

        Channel channel = ChannelContext.current();
        // 编排跑在工作线程上，那儿的日志要靠这次 wrap 才认得回是谁触发的
        streamExecutor.execute(RequestTrace.wrap(() -> {
            TenantContext.set(identity);
            ChannelContext.set(channel);
            try {
                AgentResult result = agent.run(request.query(), request.idempotencyToken(), sink);
                sink.done(traceId, result.citations(), result.citationDetails(), result.promptTokens(),
                        result.completionTokens(), result.chatPromptTokens(), result.memoryPromptTokens(),
                        result.memoryCompletionTokens(), result.plan(), result.context(), result.degraded());
                // 与同步路径同形：流式答案也要进反馈账本，点踩关联与重问检测不分通道
                feedbackService.noteAnswer(identity.conversationId(),
                        result.intent() == null ? null : result.intent().name(),
                        result.fallbackReason() == null ? null : result.fallbackReason().name(),
                        result.citations(), result.ticketId());
                agentRuns.recordAsync(traceId, result);
                emitter.complete();
                log.info("流式问答完成 intent={} cache={} degraded={}", result.intent(), result.cacheLayer(),
                        result.degraded());
            } catch (RuntimeException failure) {
                // 未预期的异常是缺陷，不当成降级路径伪装成功；也不能 completeWithError——那会让容器
                // 拿 text/event-stream 去渲染错误体，客户端连已收到的帧都读不到
                log.error("编排异常 traceId={} conversationId={}", traceId, identity.conversationId(), failure);
                sink.aborted(failure.getClass().getSimpleName() + ": " + failure.getMessage());
                emitter.complete();
            } finally {
                TenantContext.clear();
                ChannelContext.clear();
            }
        }));
        return emitter;
    }

    /**
     * 显式满意度回传（ADR 0039）：赞/踩 + 可选原因。同步与 SSE 客户端同形使用这一个端点；
     * 会话结束未评 = 无信号，端点不做任何猜测或补评。DOWN 自动关联工单与引用块进复核队列，
     * biz-mock 不可达时以 accepted=false 如实返回，不静默假装成功。
     */
    @PostMapping("/chat/feedback")
    public ResponseEntity<FeedbackAck> feedback(@Valid @RequestBody FeedbackRequest request) {
        if (!"UP".equals(request.verdict()) && !"DOWN".equals(request.verdict())) {
            return ResponseEntity.badRequest().body(new FeedbackAck(null, false, null, List.of()));
        }
        FeedbackService.Ack ack = feedbackService.recordExplicit(request.conversationId(), request.verdict(),
                request.reason());
        return ResponseEntity.ok(new FeedbackAck(ack.feedbackId(), ack.reviewQueued(), ack.ticketId(), ack.ruleIds()));
    }

    public record FeedbackRequest(String conversationId, String verdict, String reason) {
    }

    public record FeedbackAck(String feedbackId, boolean reviewQueued, String ticketId, List<String> ruleIds) {
    }

    /** 校验文案写成中文的可显示句子（ADR 0028：400 的文案进 {@code message} 回带，回显那一半在票 26）。 */
    public record ChatRequest(@NotBlank(message = "问题不能为空")
                              @Size(max = 500, message = "问题太长，上限 500 字，请精简后再问")
                              String query, String idempotencyToken) {
    }

    public record ChatResponse(String answerId, String answer, String intent, String triageLayer,
                               String cacheLayer, List<String> citations, String fallbackReason, String ticketId,
                               boolean slotAsked, int promptTokens, int completionTokens, boolean toolUsed,
                               List<AgentResult.TraceStep> trace, String promptVersion, String channel,
                               List<AgentResult.PlanStep> plan, AgentResult.ContextComposition context,
                               List<AgentResult.CitationDetail> citationDetails, boolean degraded,
                               int chatPromptTokens, int memoryPromptTokens, int memoryCompletionTokens) {

        static ChatResponse of(String answerId, AgentResult result, String channel) {
            Intent intent = result.intent();
            return new ChatResponse(answerId, result.answer(), intent == null ? null : intent.name(),
                    result.triageLayer(), result.cacheLayer().name(), result.citations(),
                    result.fallbackReason() == null ? null : result.fallbackReason().name(),
                    result.ticketId(), result.slotAsked(), result.promptTokens(), result.completionTokens(),
                    result.toolUsed(), result.trace(), result.promptVersion(), channel,
                    // 与 SSE 的 done 帧同形（票 48/49）：两个协议面都不做判空分支，空计划是空数组
                    result.plan() == null ? List.of() : result.plan(),
                    result.context() == null ? AgentResult.ContextComposition.NONE : result.context(),
                    result.citationDetails() == null ? List.of() : result.citationDetails(),
                    result.degraded(), result.chatPromptTokens(), result.memoryPromptTokens(),
                    result.memoryCompletionTokens());
        }
    }
}

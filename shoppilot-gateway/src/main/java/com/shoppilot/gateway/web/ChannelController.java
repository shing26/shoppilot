package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.EventSink;
import com.shoppilot.gateway.channel.Channel;
import com.shoppilot.gateway.channel.ChannelAdapter;
import com.shoppilot.gateway.channel.ChannelContext;
import com.shoppilot.gateway.channel.EmailAdapter;
import com.shoppilot.gateway.channel.EmailReceiptWriter;
import com.shoppilot.gateway.channel.WebhookAdapter;
import com.shoppilot.gateway.feedback.FeedbackService;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;

/**
 * 非 web 渠道的入站端点（ADR 0035 / 票 38）：webhook 族（app / miniapp / webhook 标签）整段 JSON
 * 回包；email 走全链路后把结果落成回执工单（无实时回包通道，工单即交付形态）。
 *
 * <p>渠道只是入站标签：身份仍走 JWT、会话归属仍是「店铺 + 买家」（ADR 0025）、
 * 缓存与限流防线与 web 渠道同一条；四条路径共用 {@link ChatAdmission}。
 */
@RestController
@RequestMapping("/api/v1/support")
public class ChannelController {

    private final AgentStateMachine agent;
    private final ChatAdmission admission;
    private final FeedbackService feedbackService;
    private final EmailReceiptWriter receiptWriter;
    private final WebhookAdapter webhookAdapter;
    private final EmailAdapter emailAdapter;
    /** 目录不可达的错误体沿用 ADR 0028 的唯一形状；writer 无状态，从本地 mapper 构造。 */
    private final ApiErrorWriter errors = new ApiErrorWriter(new ObjectMapper());

    public ChannelController(AgentStateMachine agent, ChatAdmission admission, FeedbackService feedbackService,
                             EmailReceiptWriter receiptWriter, WebhookAdapter webhookAdapter,
                             EmailAdapter emailAdapter) {
        this.agent = agent;
        this.admission = admission;
        this.feedbackService = feedbackService;
        this.receiptWriter = receiptWriter;
        this.webhookAdapter = webhookAdapter;
        this.emailAdapter = emailAdapter;
    }

    /** app / miniapp / webhook 三个标签共用 webhook 形态（通用 HTTP JSON 入口，无流式）。 */
    @PostMapping("/webhook/{channel}")
    public ResponseEntity<?> webhook(@PathVariable String channel,
                                     @RequestBody Map<String, Object> body,
                                     HttpServletRequest request) {
        Channel tag = Channel.fromPath(channel);
        if (tag == null || tag == Channel.WEB || tag == Channel.EMAIL) {
            return ResponseEntity.badRequest().body(ChannelResponse.rejected(channel, "渠道仅支持 app / miniapp / webhook"));
        }
        return handle(tag, webhookAdapter, body, request, false);
    }

    /** 邮件渠道：全链路 + 回执工单（ADR 0035；判据「email 全链路落工单」）。 */
    @PostMapping("/email")
    public ResponseEntity<?> email(@RequestBody Map<String, Object> body,
                                   HttpServletRequest request) {
        return handle(Channel.EMAIL, emailAdapter, body, request, true);
    }

    private ResponseEntity<?> handle(Channel tag, ChannelAdapter adapter, Map<String, Object> body,
                                     HttpServletRequest request, boolean receipt) {
        ChannelContext.set(tag);
        try {
            ChannelAdapter.NormalizedChat inbound;
            try {
                inbound = adapter.normalize(body);
            } catch (IllegalArgumentException malformed) {
                return ResponseEntity.badRequest().body(ChannelResponse.rejected(tag.label(), malformed.getMessage()));
            }
            // 归一之后才知道「回我哪儿」，所以渠道上下文要**再设一次**把 contact 补上（round26 票 86）。
            // 这一次必须排在 admission.check 之前：限流那条路也会落工单，它同样要带上目标。
            ChannelContext.set(tag, inbound.contact());
            // 票 96：会话 id 两格派生。请求头显式给出的优先（与幂等 token 同一哲学：显式 > 派生）；
            // 没有头时用适配器派生的会话 id——没有派生时保持 AuthFilter 的现状（随机 UUID）。
            // 只换会话坐标，不碰身份：tenantId/customerId 原样保留（ADR 0025 渠道不参与身份）。
            String headerConversation = request.getHeader("X-Conversation-Id");
            if ((headerConversation == null || headerConversation.isBlank())
                    && inbound.conversationId() != null && !inbound.conversationId().isBlank()) {
                TenantContext.Identity current = TenantContext.current();
                TenantContext.set(new TenantContext.Identity(current.tenantId(), current.customerId(),
                        inbound.conversationId()));
            }
            ChatAdmission.Guard guard = admission.check(request, inbound.query());
            if (!guard.allowed()) {
                // AC7：目录不可达与限流语义不同，503 + 理由码；不建会话/工单、无 Retry-After。
                if (ChatAdmission.CATALOG_UNAVAILABLE.equals(guard.catalogRejection())) {
                    return errors.entity(HttpStatus.SERVICE_UNAVAILABLE.value(),
                            ChatAdmission.CATALOG_UNAVAILABLE, "店铺目录暂时不可用，请稍后再试");
                }
                // 与同步端点同语义的 429，回包体带渠道与工单号；Retry-After 供调用方退避
                return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, guard.retryAfterMs() / 1000)))
                        .body(ChannelResponse.rateLimited(tag.label(), guard.ticketId()));
            }
            // 幂等 token：客户端显式给的优先；没有就从平台 message id 派生的 clientToken 补上（票 96），
            // 让幂等走 clientToken 那条路而不是「不含渠道、靠参数猜」的派生路径。
            String idempotencyToken = (inbound.idempotencyToken() != null && !inbound.idempotencyToken().isBlank())
                    ? inbound.idempotencyToken() : inbound.clientToken();
            AgentResult result = agent.run(inbound.query(), idempotencyToken, EventSink.NOOP);
            TenantContext.Identity identity = TenantContext.current();
            feedbackService.noteAnswer(identity.conversationId(),
                    result.intent() == null ? null : result.intent().name(),
                    result.fallbackReason() == null ? null : result.fallbackReason().name(),
                    result.citations(), result.ticketId());
            String receiptTicketId = null;
            if (receipt) {
                // 答案本身是降级（已有可查工单）就不再叠一张回执；正常答案落回执单作为交付形态
                receiptTicketId = result.ticketId() != null ? result.ticketId()
                        : receiptWriter.writeReceipt(inbound.query(), result.answer(), inbound.contact()).orElse(null);
            }
            return ResponseEntity.ok(new ChannelResponse(tag.label(), adapter.streaming(), adapter.canFollowUp(),
                    RequestTrace.traceId(), TenantContext.current().conversationId(), result.answer(),
                    result.intent() == null ? null : result.intent().name(), result.citations(),
                    result.fallbackReason() == null ? null : result.fallbackReason().name(),
                    result.ticketId(), receiptTicketId, result.promptVersion(), result.trace()));
        } finally {
            ChannelContext.clear();
        }
    }

    /**
     * 整段 JSON 回包（webhook/email 无流式）。@param conversationId 本条消息实际落进的会话
     * （票 96：调用方不传会话头时这里是适配器派生的值）；@param receiptTicketId 邮件渠道的交付工单号
     */
    public record ChannelResponse(String channel, boolean streaming, boolean canFollowUp, String answerId,
                                  String conversationId, String answer, String intent, List<String> citations,
                                  String fallbackReason, String ticketId, String receiptTicketId,
                                  String promptVersion, List<AgentResult.TraceStep> trace) {

        static ChannelResponse rejected(String channel, String message) {
            return new ChannelResponse(channel, false, false, null, null, message, null, List.of(), null, null, null,
                    null, List.of());
        }

        static ChannelResponse rateLimited(String channel, String ticketId) {
            return new ChannelResponse(channel, false, false, null, null, "当前咨询人数较多，请稍后再试。", null, List.of(),
                    "RATE_LIMITED", ticketId, null, null, List.of());
        }
    }
}

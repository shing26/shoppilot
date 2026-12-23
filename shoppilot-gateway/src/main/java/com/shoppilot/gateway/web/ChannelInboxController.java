package com.shoppilot.gateway.web;

import com.shoppilot.gateway.channel.ChannelConversationStore;
import com.shoppilot.gateway.channel.ChannelInboxEventBus;
import com.shoppilot.gateway.channel.FeishuReplySender;
import com.shoppilot.gateway.copilot.CopilotAudit;
import com.shoppilot.gateway.copilot.CopilotDraftService;
import com.shoppilot.gateway.identity.TenantContext;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.ArrayList;

/**
 * 渠道会话收件箱（票 175）：坐席查看飞书会话、接管、回复、释放。
 *
 * <p>挂在 /api/v1/support/ops/** 下，复用 ops 鉴权；租户只从 TenantContext 取，
 * 不接受查询参数。会话 id 不能跨租户读取，因为 Redis 键里带 tenant。
 */
@RestController
@RequestMapping("/api/v1/support/ops/channel-conversations")
public class ChannelInboxController {

    private static final String FEISHU_CHAT_PREFIX = "feishu:chat:";

    private final ChannelConversationStore store;
    private final ChannelInboxEventBus events;
    private final FeishuReplySender replySender;
    private final CopilotDraftService copilot;
    private final CopilotAudit copilotAudit;

    public ChannelInboxController(ChannelConversationStore store, ChannelInboxEventBus events,
                                  FeishuReplySender replySender, CopilotDraftService copilot,
                                  CopilotAudit copilotAudit) {
        this.store = store;
        this.events = events;
        this.replySender = replySender;
        this.copilot = copilot;
        this.copilotAudit = copilotAudit;
    }

    public record ReplyRequest(String text, String draftId, String draftText, int citationCount) {
    }

    public record RejectDraftRequest(String draftId, int citationCount) {
    }

    @GetMapping
    public Map<String, Object> list() {
        List<ChannelConversationStore.Conversation> conversations = store.list(tenant());
        return Map.of("conversations", conversations);
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        return events.subscribe(tenant());
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> detail(@PathVariable String id) {
        ChannelConversationStore.Conversation conversation = store.find(tenant(), id);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(conversation);
    }

    @PostMapping("/{id}/read")
    public ResponseEntity<?> read(@PathVariable String id) {
        ChannelConversationStore.Conversation conversation = store.markRead(tenant(), id);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("conversation", conversation));
    }

    @PostMapping("/{id}/takeover")
    public ResponseEntity<?> takeover(@PathVariable String id) {
        String actor = TenantContext.current().actor();
        ChannelConversationStore.Conversation conversation = store.takeover(tenant(), id, actor);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        boolean noticeSent = sendNotice(id, "人工坐席 " + actor + " 已接入，请稍候。", conversation.channel());
        CopilotDraftService.Suggestion suggestion = null;
        try {
            if (copilot != null) {
                suggestion = copilot.generate(tenant(), conversation.customerId(), id,
                        toCopilotMessages(conversation.messages()));
            }
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(ChannelInboxController.class)
                    .warn("生成 Copilot 草稿失败，接管降级为无草稿: {}", failure.getMessage());
        }
        if (suggestion == null) {
            suggestion = CopilotDraftService.Suggestion.degraded("", Map.of(), "COPILOT_DISABLED");
        }
        return ResponseEntity.ok(Map.of(
                "conversation", conversation,
                "noticeSent", noticeSent,
                "copilot", Map.of(
                        "summary", suggestion.summary(),
                        "slots", suggestion.slots(),
                        "draft", suggestion.draft(),
                        "draftId", suggestion.draftId(),
                        "citations", suggestion.citations(),
                        "degraded", suggestion.degraded(),
                        "degradedReason", suggestion.degradedReason())));
    }

    @PostMapping("/{id}/reject-draft")
    public ResponseEntity<?> rejectDraft(@PathVariable String id,
                                         @RequestBody(required = false) RejectDraftRequest request) {
        ChannelConversationStore.Conversation conversation = store.find(tenant(), id);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        if (!"AGENT".equals(conversation.status())) {
            return ResponseEntity.status(409).body(Map.of("error", "请先接管会话再拒绝草稿"));
        }
        String actor = TenantContext.current().actor();
        if (conversation.assignee() != null && !conversation.assignee().equals(actor)) {
            return ResponseEntity.status(409).body(Map.of("error", "这张会话已由 " + conversation.assignee() + " 接管"));
        }
        String draftId = request == null || request.draftId() == null ? "" : request.draftId();
        copilotAudit.publish(tenant(), id, draftId, CopilotAudit.REJECTED,
                request == null ? 0 : safeCitationCount(request.citationCount()));
        return ResponseEntity.ok(Map.of("rejected", true, "draftId", draftId, "decision", CopilotAudit.REJECTED));
    }

    @PostMapping("/{id}/release")
    public ResponseEntity<?> release(@PathVariable String id) {
        ChannelConversationStore.Conversation conversation = store.release(tenant(), id);
        if (conversation == null) {
            return ResponseEntity.notFound().build();
        }
        boolean noticeSent = sendNotice(id, "已切回智能助手，继续为您服务。", conversation.channel());
        return ResponseEntity.ok(Map.of("conversation", conversation, "noticeSent", noticeSent));
    }

    @PostMapping("/{id}/reply")
    public ResponseEntity<?> reply(@PathVariable String id, @RequestBody(required = false) ReplyRequest request) {
        String text = request == null || request.text() == null ? "" : request.text().trim();
        if (text.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "回复内容不能为空"));
        }
        ChannelConversationStore.Conversation current = store.find(tenant(), id);
        if (current == null) {
            return ResponseEntity.notFound().build();
        }
        String actor = TenantContext.current().actor();
        if (!"AGENT".equals(current.status())) {
            return ResponseEntity.status(409).body(Map.of("error", "请先接管会话再回复"));
        }
        if (current.assignee() != null && !current.assignee().equals(actor)) {
            return ResponseEntity.status(409).body(Map.of("error", "这张会话已由 " + current.assignee() + " 接管"));
        }
        if ("feishu".equals(current.channel())) {
            try {
                replySender.send(chatId(id), text);
            } catch (Exception failure) {
                return ResponseEntity.status(502).body(Map.of("error", "飞书发送失败，未写入会话记录"));
            }
        }
        ChannelConversationStore.Conversation conversation =
                store.recordAgentReply(tenant(), id, actor, text);
        recordDraftDecision(id, request, text);
        return ResponseEntity.ok(Map.of("conversation", conversation));
    }

    private void recordDraftDecision(String conversationId, ReplyRequest request, String sentText) {
        if (request == null || request.draftId() == null || request.draftId().isBlank()) {
            return;
        }
        String draftText = request.draftText() == null ? "" : request.draftText().trim();
        String decision = draftText.equals(sentText) ? CopilotAudit.ADOPTED : CopilotAudit.MODIFIED;
        copilotAudit.publish(tenant(), conversationId, request.draftId(), decision,
                safeCitationCount(request.citationCount()));
    }

    private static int safeCitationCount(int count) {
        return count <= 0 ? 0 : Math.min(1000, count);
    }

    private static List<CopilotDraftService.ChannelMessage> toCopilotMessages(
            List<ChannelConversationStore.Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }
        List<CopilotDraftService.ChannelMessage> result = new ArrayList<>(messages.size());
        for (ChannelConversationStore.Message message : messages) {
            if (message != null) {
                result.add(new CopilotDraftService.ChannelMessage(message.role(), message.text()));
            }
        }
        return result;
    }

    private boolean sendNotice(String conversationId, String text, String channel) {
        if (!"feishu".equals(channel)) {
            return false;
        }
        try {
            replySender.send(chatId(conversationId), text);
            return true;
        } catch (Exception failure) {
            return false;
        }
    }

    private static String chatId(String conversationId) {
        if (conversationId == null || !conversationId.startsWith(FEISHU_CHAT_PREFIX)) {
            throw new IllegalArgumentException("不是飞书会话：" + conversationId);
        }
        return conversationId.substring(FEISHU_CHAT_PREFIX.length());
    }

    private static String tenant() {
        return TenantContext.current().tenantId();
    }
}

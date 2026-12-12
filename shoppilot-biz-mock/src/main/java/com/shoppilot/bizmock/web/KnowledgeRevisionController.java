package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.service.KnowledgeRevisionService;
import com.shoppilot.tool.audit.ActorHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 知识修订端点（round43 票 185 / ADR 0078；B14-SP / ADR 0092 加发布子状态）。
 *
 * <p>浏览器只跟同源网关说话，这里由网关用内部令牌代理（票 186）。错误三分：形状错 400
 * （附稿请求缺字段 / 意图不是政策意图）、不存在 404（跨租户同样落在「不确认存在」）、
 * 状态不允许 409（未复核先附稿、重复发布、非 FAILED 重试）。B14-SP 起重复发布 / 非法重试
 * 的 409 带机器可读 {@code error} 码（{@code revision.effective} / {@code revision.publish.in_progress}），
 * 网关与前端据此区分，不靠中文文案猜。
 */
@RestController
public class KnowledgeRevisionController {

    private final KnowledgeRevisionService service;

    public KnowledgeRevisionController(KnowledgeRevisionService service) {
        this.service = service;
    }

    /** 附稿：挂在已复核完成的反馈下。X-Actor 两个头由网关从已验签令牌解出后下发。 */
    @PostMapping("/api/feedback/{feedbackId}/revision")
    public ResponseEntity<?> submit(
            @PathVariable String feedbackId,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            KnowledgeRevisionService.validateDraft(body.get("title"), body.get("body"),
                    body.get("intent"), body.get("domain"), body.get("scope"));
        } catch (IllegalArgumentException invalidShape) {
            return ResponseEntity.badRequest().body(Map.of("error", invalidShape.getMessage()));
        }
        try {
            return ResponseEntity.ok(service.submit(feedbackId, ActorHeaders.of(actor, actorAuthenticated),
                    body.get("title"), body.get("body"), body.get("intent"), body.get("domain"),
                    body.get("scope")));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException premature) {
            return conflict(premature);
        }
    }

    @PostMapping("/api/knowledge/revisions/{id}/publish")
    public ResponseEntity<?> publish(
            @PathVariable String id,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            return ResponseEntity.ok(service.publish(id, ActorHeaders.of(actor, actorAuthenticated)));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException illegalTransition) {
            return conflict(illegalTransition);
        }
    }

    /** B14-SP：失败原 id 重试（只有 FAILED 可走）。 */
    @PostMapping("/api/knowledge/revisions/{id}/retry")
    public ResponseEntity<?> retry(
            @PathVariable String id,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            return ResponseEntity.ok(service.retry(id, ActorHeaders.of(actor, actorAuthenticated)));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException illegalTransition) {
            return conflict(illegalTransition);
        }
    }

    @PostMapping("/api/knowledge/revisions/{id}/reject")
    public ResponseEntity<?> reject(
            @PathVariable String id,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            return ResponseEntity.ok(service.reject(id, ActorHeaders.of(actor, actorAuthenticated)));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException illegalTransition) {
            return conflict(illegalTransition);
        }
    }

    /** 网关编排回报「生效」（B14-SP）：仅内部令牌可达，操作人从已验签令牌解出的头取。 */
    @PostMapping("/api/knowledge/revisions/{id}/effective")
    public ResponseEntity<?> markEffective(
            @PathVariable String id,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            return ResponseEntity.ok(service.markEffective(id,
                    ((Number) body.get("targetEpoch")).longValue(),
                    ((Number) body.get("kbEpoch")).longValue(),
                    ActorHeaders.of(actor, actorAuthenticated)));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException illegalTransition) {
            return conflict(illegalTransition);
        }
    }

    /** 网关编排回报「失败」（B14-SP）。 */
    @PostMapping("/api/knowledge/revisions/{id}/failed")
    public ResponseEntity<?> markFailed(
            @PathVariable String id,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String actorAuthenticated) {
        try {
            Object raw = body.get("error");
            long target = ((Number) body.get("targetEpoch")).longValue();
            long kbEpoch = body.get("kbEpoch") instanceof Number n ? n.longValue() : target;
            return ResponseEntity.ok(service.markFailed(id, target, kbEpoch,
                    raw == null ? null : String.valueOf(raw),
                    ActorHeaders.of(actor, actorAuthenticated)));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        } catch (IllegalStateException illegalTransition) {
            return conflict(illegalTransition);
        }
    }

    /** 网关编排在锁内读单条修订正文（含归属检查）。 */
    @GetMapping("/api/knowledge/revisions/{id}")
    public ResponseEntity<?> get(@PathVariable String id) {
        try {
            return ResponseEntity.ok(service.getForCurrentTenant(id));
        } catch (IllegalArgumentException notFound) {
            return ResponseEntity.notFound().build();
        }
    }

    /** 本店修订列表（发布面前置）。 */
    @GetMapping("/api/knowledge/revisions")
    public ResponseEntity<?> list(@RequestParam(value = "status", required = false) String status) {
        return ResponseEntity.ok(service.listForCurrentTenant(status));
    }

    /**
     * ingest 拉取口：跨租户、只吐 PUBLISHED。挂在 {@code /api/admin/} 段——那是
     * {@code InternalAuthFilter} 的平台段（免租户上下文），语义正好是「平台级只读数据面」。
     */
    @GetMapping("/api/admin/knowledge/revisions")
    public ResponseEntity<?> publishedForIngest() {
        return ResponseEntity.ok(service.listPublishedAcrossTenants());
    }

    /** 409 带机器可读错误码：重复发布（EFFECTIVE / PENDING）与非法重试用同一个出口。 */
    private static ResponseEntity<?> conflict(IllegalStateException failure) {
        String code = failure.getMessage();
        if (KnowledgeRevisionService.ERROR_EFFECTIVE.equals(code)
                || KnowledgeRevisionService.ERROR_IN_PROGRESS.equals(code)) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", code));
        }
        return ResponseEntity.status(HttpStatus.CONFLICT).build();
    }
}

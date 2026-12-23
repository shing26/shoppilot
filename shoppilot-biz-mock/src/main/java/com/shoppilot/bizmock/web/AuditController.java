package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.AuditEventRow;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditView;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 审计查询（round23 票 71 / ADR 0056）。
 *
 * <p>读之前先收流（惰性消费），所以查得到的事件不依赖任何后台线程还活着——这一点在
 * 「进程重启后审计还在不在」上尤其要紧。
 *
 * <p>租户隔离走 {@code @TenantId} + {@code InternalAuthFilter} 的租户上下文；跨店审计查不到。
 */
@RestController
@RequestMapping("/api/audit")
public class AuditController {

    private static final int MAX_LIMIT = 200;

    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<AuditView> list(@RequestParam(required = false) String action,
                                @RequestParam(required = false) String objectId,
                                @RequestParam(defaultValue = "50") int limit) {
        int capped = Math.max(1, Math.min(limit, MAX_LIMIT));
        int fetch = objectId == null || objectId.isBlank() ? capped : MAX_LIMIT;
        String tenantId = TenantContextHolder.tenantIdOrNull();
        return auditService.recent(action, fetch).stream()
                .filter(row -> tenantId == null || tenantId.equals(row.getTenantId()))
                .filter(row -> objectId == null || objectId.isBlank() || objectId.equals(row.getObjectId()))
                .limit(capped)
                .map(AuditController::toView)
                .toList();
    }

    /**
     * 网关内部审计写入（AC-MEM-1）：只服务已校验内部令牌与租户上下文的调用方。
     * 操作人从 {@code X-Actor} / {@code X-Actor-Authenticated} 还原，与既有审计口径一致。
     */
    @PostMapping
    @Transactional
    public AuditView publish(@RequestBody PublishRequest request) {
        Actor actor = ActorContext.actor();
        auditService.publish(request.action(), request.objectType(), request.objectId(), actor, request.detail());
        return new AuditView(null, request.action(), request.objectType(), request.objectId(), actor.name(),
                request.detail(), java.time.Instant.now(), actor.authenticated());
    }

    private static AuditView toView(AuditEventRow row) {
        return new AuditView(row.getEventId(), row.getAction(), row.getObjectType(), row.getObjectId(),
                row.getActor(), row.getDetail(), row.getOccurredAt(), row.isActorAuthenticated());
    }

    public record PublishRequest(String action, String objectType, String objectId, String detail) {
    }
}

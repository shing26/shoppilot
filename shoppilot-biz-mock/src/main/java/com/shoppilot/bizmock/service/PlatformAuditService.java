package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.domain.PlatformAuditEventRow;
import com.shoppilot.bizmock.repo.PlatformAuditEventRowRepository;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditEvent;
import com.shoppilot.tool.audit.PlatformAuditView;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 平台审计账本（B15-SP / ADR 0093）：写 {@code platform_audit_event}，无 tenant_id。
 *
 * <p>所有事件都具名且 {@code actor.authenticated=true}；令牌、ops token、邀请码、口令哈希
 * 一律不进 detail。查询由 {@code /api/platform/audit} 经平台令牌读。
 */
@Service
public class PlatformAuditService {

    private final PlatformAuditEventRowRepository repository;

    public PlatformAuditService(PlatformAuditEventRowRepository repository) {
        this.repository = repository;
    }

    /** 记一条平台审计；强制具名且 authenticated=true，拒收 SYSTEM 与未认证 actor。 */
    @Transactional
    public void publish(String action, String objectType, String objectId, Actor actor, String detail) {
        if (actor == null || actor.name() == null || actor.name().isBlank() || !actor.authenticated()
                || Actor.SYSTEM.name().equals(actor.name())) {
            // 本轮平台业务动作都有具名操作人；SYSTEM 只允许无操作人的系统内部事件，不得进平台账本。
            throw new IllegalArgumentException("平台审计必须具名且 authenticated=true");
        }
        repository.save(new PlatformAuditEventRow(UUID.randomUUID().toString(), AuditEvent.CURRENT_SCHEMA,
                action, objectType, objectId, actor.name(), true, detail, Instant.now()));
    }

    /** 三参重载保留给既有调用：等价于 objectId 为空。 */
    @Transactional(readOnly = true)
    public List<PlatformAuditView> recent(String action, String operator, int limit) {
        return recent(action, operator, null, limit);
    }

    /** SP-5：action / operator / objectId 按 AND 组合，空值忽略；limit 夹在 1..200。 */
    @Transactional(readOnly = true)
    public List<PlatformAuditView> recent(String action, String operator, String objectId, int limit) {
        Pageable page = PageRequest.of(0, Math.max(1, Math.min(limit, 200)));
        List<PlatformAuditEventRow> rows = repository.search(normalize(action), normalize(operator),
                normalize(objectId), page);
        return rows.stream().map(r -> new PlatformAuditView(r.getEventId(), r.getAction(), r.getObjectType(),
                r.getObjectId(), r.getActor(), r.isActorAuthenticated(), r.getDetail(), r.getOccurredAt())).toList();
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}

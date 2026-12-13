package com.shoppilot.tool.audit;

import java.time.Instant;

/** 平台审计视图（B15-SP）：平台账本无 tenant_id，actor 具名且 authenticated=true。 */
public record PlatformAuditView(String eventId, String action, String objectType, String objectId,
                                String actor, boolean actorAuthenticated, String detail, Instant occurredAt) {
}

package com.shoppilot.bizmock.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** 平台审计账本行（B15-SP / ADR 0093）。无 tenant_id；actor 具名且 authenticated=true。 */
@Entity
@Table(name = "platform_audit_event")
public class PlatformAuditEventRow {

    @Id
    @Column(name = "event_id", length = 64)
    private String eventId;

    @Column(name = "schema_version", nullable = false)
    private int schemaVersion;

    @Column(name = "action", nullable = false, length = 40)
    private String action;

    @Column(name = "object_type", nullable = false, length = 24)
    private String objectType;

    @Column(name = "object_id", nullable = false, length = 64)
    private String objectId;

    @Column(name = "actor", nullable = false, length = 64)
    private String actor;

    @Column(name = "actor_authenticated", nullable = false)
    private boolean actorAuthenticated;

    @Column(name = "detail", length = 255)
    private String detail;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    protected PlatformAuditEventRow() {
    }

    public PlatformAuditEventRow(String eventId, int schemaVersion, String action, String objectType,
                                 String objectId, String actor, boolean actorAuthenticated,
                                 String detail, Instant occurredAt) {
        this.eventId = eventId;
        this.schemaVersion = schemaVersion;
        this.action = action;
        this.objectType = objectType;
        this.objectId = objectId;
        this.actor = actor;
        this.actorAuthenticated = actorAuthenticated;
        this.detail = detail;
        this.occurredAt = occurredAt;
    }

    public String getEventId() {
        return eventId;
    }

    public String getAction() {
        return action;
    }

    public String getObjectType() {
        return objectType;
    }

    public String getObjectId() {
        return objectId;
    }

    public String getActor() {
        return actor;
    }

    public boolean isActorAuthenticated() {
        return actorAuthenticated;
    }

    public String getDetail() {
        return detail;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }
}

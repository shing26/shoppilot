package com.shoppilot.bizmock.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Duration;
import java.time.Instant;

/**
 * 平台运营者（B15-SP / ADR 0093）。**没有 tenant_id**：平台账号不是租户账号（D4）。
 * 具名、可登录、可吊销到个人；口令只存 BCrypt 哈希。
 */
@Entity
@Table(name = "platform_operators", uniqueConstraints =
        @UniqueConstraint(name = "uk_platform_operators_username", columnNames = {"username"}))
public class PlatformOperator {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";

    @Id
    @Column(name = "id", length = 32)
    private String id;

    @Column(name = "username", nullable = false, length = 64)
    private String username;

    @Column(name = "display_name", length = 64)
    private String displayName;

    @Column(name = "password_hash", nullable = false, length = 100)
    private String passwordHash;

    @Column(name = "password_version", nullable = false)
    private int passwordVersion;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "failed_attempts", nullable = false)
    private int failedAttempts;

    @Column(name = "locked_until")
    private Instant lockedUntil;

    @Column(name = "last_failed_at")
    private Instant lastFailedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    protected PlatformOperator() {
    }

    public PlatformOperator(String id, String username, String displayName, String passwordHash, Instant createdAt) {
        this.id = id;
        this.username = username;
        this.displayName = displayName;
        this.passwordHash = passwordHash;
        this.status = STATUS_ACTIVE;
        this.createdAt = createdAt;
        this.updatedAt = createdAt;
    }

    public boolean active() {
        return STATUS_ACTIVE.equals(status);
    }

    public void disable() {
        this.status = STATUS_DISABLED;
        this.updatedAt = Instant.now();
    }

    public void enable() {
        this.status = STATUS_ACTIVE;
        this.updatedAt = Instant.now();
    }

    /** 改密推进版本，旧令牌的 pv 随即落后（≤5s 内被平台拦截器拒绝）。 */
    public void changePassword(String hash) {
        this.passwordHash = hash;
        this.passwordVersion += 1;
        this.updatedAt = Instant.now();
    }

    public boolean lockedAt(Instant now) {
        return lockedUntil != null && lockedUntil.isAfter(now);
    }

    public int recordFailure(Instant now, Duration window) {
        boolean windowExpired = lastFailedAt == null || lastFailedAt.plus(window).isBefore(now);
        this.failedAttempts = windowExpired ? 1 : this.failedAttempts + 1;
        this.lastFailedAt = now;
        return this.failedAttempts;
    }

    public void lockUntil(Instant until) {
        this.lockedUntil = until;
    }

    public void clearFailures() {
        this.failedAttempts = 0;
        this.lastFailedAt = null;
        this.lockedUntil = null;
    }

    public String getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public int getPasswordVersion() {
        return passwordVersion;
    }

    public String getStatus() {
        return status;
    }

    public int getFailedAttempts() {
        return failedAttempts;
    }

    public Instant getLockedUntil() {
        return lockedUntil;
    }

    public Instant getLastFailedAt() {
        return lastFailedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}

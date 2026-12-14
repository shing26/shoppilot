package com.shoppilot.bizmock.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** 租户 = 店铺（ADR 0004）。平台不作为租户，因此本表不带归属列。 */
@Entity
@Table(name = "tenants")
public class Tenant {

    public static final String STATUS_DRAFT = "DRAFT";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";
    public static final String DOMAIN_ECOMMERCE = "ECOMMERCE";
    public static final String DOMAIN_HOTEL = "HOTEL";

    @Id
    @Column(name = "id", length = 32)
    private String id;

    @Column(name = "name", nullable = false, length = 64)
    private String name;

    /** 店铺大促包量配额，供网关租户级限流读取。 */
    @Column(name = "rate_limit_qps", nullable = false)
    private int rateLimitQps;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "domain", nullable = false, length = 16)
    private String domain;

    @Column(name = "business", length = 255)
    private String business;

    @Column(name = "guarantees", length = 512)
    private String guarantees;

    @Column(name = "updated_at")
    private Instant updatedAt;

    protected Tenant() {
    }

    public Tenant(String id, String name, int rateLimitQps) {
        this(id, name, rateLimitQps, STATUS_ACTIVE, DOMAIN_ECOMMERCE, null, null, null);
    }

    /** 平台建店用：显式 status/domain（新租户 DRAFT），业务字段可空。 */
    public Tenant(String id, String name, int rateLimitQps, String status, String domain,
                  String business, String guarantees, Instant updatedAt) {
        this.id = id;
        this.name = name;
        this.rateLimitQps = rateLimitQps;
        this.status = status;
        this.domain = domain;
        this.business = business;
        this.guarantees = guarantees;
        this.updatedAt = updatedAt;
    }

    public boolean active() {
        return STATUS_ACTIVE.equals(status);
    }

    public void setStatus(String status) {
        this.status = status;
        this.updatedAt = Instant.now();
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public int getRateLimitQps() {
        return rateLimitQps;
    }

    public String getStatus() {
        return status;
    }

    public String getDomain() {
        return domain;
    }

    public String getBusiness() {
        return business;
    }

    public String getGuarantees() {
        return guarantees;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}

package com.shoppilot.tool.tenant;

import com.shoppilot.tool.identity.ActivationTicket;

import java.time.Instant;

/** 租户/店铺视图（B15-SP）：建店响应的邀请码只在 activation 里出现一次。 */
public record TenantView(String tenantId, String name, String domain, String status, int rateLimitQps,
                         String business, String guarantees, Instant updatedAt, ActivationTicket activation) {

    public TenantView(String tenantId, String name, String domain, String status, int rateLimitQps,
                      String business, String guarantees) {
        this(tenantId, name, domain, status, rateLimitQps, business, guarantees, null, null);
    }
}

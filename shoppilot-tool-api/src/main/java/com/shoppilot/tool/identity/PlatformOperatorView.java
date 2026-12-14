package com.shoppilot.tool.identity;

import java.time.Instant;

/**
 * 平台运营者视图（B15-SP / ADR 0093）。平台账号不是租户账号，没有 tenant_id。
 *
 * <p>刻意不含口令哈希：签名密钥与哈希都不出 biz-mock。
 */
public record PlatformOperatorView(String id, String username, String displayName, String status,
                                   int passwordVersion, Instant createdAt, Instant updatedAt) {
    public boolean active() {
        return "ACTIVE".equals(status);
    }
}

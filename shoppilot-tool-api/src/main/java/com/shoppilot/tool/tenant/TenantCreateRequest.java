package com.shoppilot.tool.tenant;

/** 建店请求（B15-SP）：同事务创建首 ADMIN 并生成邀请码。 */
public record TenantCreateRequest(String tenantId, String name, String domain, int rateLimitQps,
                                  String adminUsername, String adminDisplayName) {
}

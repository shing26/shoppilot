package com.shoppilot.tool.tenant;

/** 租户状态变更请求：只允许 ACTIVE / DISABLED。 */
public record TenantStatusRequest(String status) {
}

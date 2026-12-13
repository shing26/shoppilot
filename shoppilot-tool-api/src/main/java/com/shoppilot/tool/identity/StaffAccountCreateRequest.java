package com.shoppilot.tool.identity;

/** 员工创建请求（B15-SP）：租户 ADMIN 只能建 AGENT。 */
public record StaffAccountCreateRequest(String username, String displayName) {
}

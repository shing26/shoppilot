package com.shoppilot.tool.identity;

/** 员工视图（B15-SP）：列表不含哈希与邀请码。 */
public record StaffAccountView(String accountId, String tenantId, String username, UserRole role,
                               String displayName, boolean active, boolean pendingActivation) {
}

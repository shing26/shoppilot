package com.shoppilot.tool.identity;

/**
 * 一次性邀请码激活请求（B15-SP / D3）。
 *
 * <p>{@code code} 是一次性凭证；{@code newPassword} 由持有人设置，服务端不预置任何口令。
 */
public record AccountActivationRequest(String tenantId, String username, String code, String newPassword) {
}

package com.shoppilot.tool.identity;

/** 平台账号登录请求（B15-SP）。租户账号走 /auth/login，二者分表分口。 */
public record PlatformLoginRequest(String username, String password) {
}

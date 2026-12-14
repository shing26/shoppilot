package com.shoppilot.tool.identity;

/** 一次性 bootstrap 请求（B15-SP / ADR 0093）。ops token 由头部给，不进请求体。 */
public record PlatformBootstrapRequest(String username, String password, String displayName) {
}

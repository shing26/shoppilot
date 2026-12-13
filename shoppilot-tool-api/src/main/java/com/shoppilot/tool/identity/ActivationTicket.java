package com.shoppilot.tool.identity;

import java.time.Instant;

/** 一次性邀请码的明文回执（B15-SP）：只在创建/重发的那一次响应里出现，库里只存哈希。 */
public record ActivationTicket(String username, String code, Instant expiresAt) {
}

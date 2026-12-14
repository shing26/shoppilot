package com.shoppilot.bizmock.tenant;

import com.shoppilot.tool.audit.Actor;

/**
 * 已验签的操作人上下文（B15-SP / ADR 0093）。
 *
 * <p>唯一写入方是 {@code InternalAuthFilter}：它只在内部凭证校验通过后，从网关下发的
 * {@code X-Actor} / {@code X-Actor-Authenticated} 读取。**本服务不接受请求体或普通客户端直传的
 * 自报身份**（草案 D1-A 的 {@code X-Platform-Operator} 自报头已被否决，v1.0 不存在该头）。
 *
 * <p>取不到或标记为未认证时返回 {@link Actor#SYSTEM}——往严的一边倒：本轮平台业务动作
 * 必须具名且 authenticated=true，缺了就说明调用链不对，而不是悄悄落一个假名。
 */
public final class ActorContext {

    private static final ThreadLocal<Actor> CURRENT = new ThreadLocal<>();

    private ActorContext() {
    }

    public static void set(String name, boolean authenticated) {
        if (name != null && !name.isBlank() && authenticated) {
            CURRENT.set(Actor.authenticated(name.trim()));
        } else {
            CURRENT.remove();
        }
    }

    /** 当前具名且已认证的操作人；缺失时返回 SYSTEM（调用方应据此判定是否拒绝）。 */
    public static Actor actor() {
        Actor actor = CURRENT.get();
        return actor == null ? Actor.SYSTEM : actor;
    }

    public static boolean authenticated() {
        return CURRENT.get() != null;
    }

    public static void clear() {
        CURRENT.remove();
    }
}

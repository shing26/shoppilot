package com.shoppilot.gateway.identity;

/**
 * 平台身份上下文（B15-SP / ADR 0093 / D1）。与 {@link TenantContext} 并存，互不替代。
 *
 * <p>唯一写入方是 {@code AuthFilter} 的平台分支（按路径前缀 {@code /api/v1/support/platform/**}
 * 二选一验签）。平台令牌没有 tenant，因此**不写 TenantContext**；平台令牌在任何租户路径上 401，
 * 租户令牌在任何平台路径上 401。
 *
 * <p>用 ThreadLocal 与 TenantContext 同族理由：虚拟线程下必须在 finally 显式 clear。
 */
public final class PlatformContext {

    private static final ThreadLocal<Identity> CURRENT = new ThreadLocal<>();

    private PlatformContext() {
    }

    /** 平台已验签身份。pv 是口令版本，供拦截器与服务端 status/pv 短 TTL 校验。 */
    public record Identity(String operatorId, String username, String conversationId, int passwordVersion) {
    }

    public static void set(Identity identity) {
        CURRENT.set(identity);
    }

    public static Identity current() {
        Identity identity = CURRENT.get();
        if (identity == null) {
            throw new IllegalStateException("缺少平台身份，拒绝执行");
        }
        return identity;
    }

    public static boolean present() {
        return CURRENT.get() != null;
    }

    public static void clear() {
        CURRENT.remove();
    }
}

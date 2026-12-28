package com.shoppilot.gateway.llm;

import com.shoppilot.gateway.config.GatewayProperties;

import java.util.Locale;

/**
 * LLM 模式与真实模型凭据的启动前守卫。
 *
 * <p>失败必须发生在创建任何模型客户端之前：{@code demo}/{@code perf}/{@code replay}
 * 永不构造 OpenAI 兼容或 Ollama 客户端；{@code dev} 缺 key、占位 key 或空 base-url
 * 直接 fail-fast，绝不静默降级成 local，也绝不发出任何 HTTP 请求。
 */
public final class LlmModeGuard {

    public static final String DEV = "dev";
    public static final String LOCAL = "local";
    public static final String PERF = "perf";
    public static final String DEMO = "demo";
    public static final String REPLAY = "replay";

    private static final String PLACEHOLDER_KEY = "sk-replace-me";
    private static final String PLACEHOLDER_PREFIX = "replace-with-";

    private LlmModeGuard() {
    }

    /** 绑定层已用正则挡非法值；这里再挡直接构造配置（测试、脚本或绕过绑定）的路径。 */
    public static void validate(GatewayProperties.Llm llm) {
        if (llm == null) {
            throw new IllegalStateException(
                    "shoppilot.llm 配置缺失：请设置 SHOPPILOT_LLM_MODE=demo|perf|local|dev|replay");
        }
        String mode = normalize(llm.mode());
        if (!isSupported(mode)) {
            throw new IllegalStateException(
                    "不支持的 SHOPPILOT_LLM_MODE=" + displayMode(llm.mode())
                            + "；只允许 demo|perf|local|dev|replay");
        }
        if (DEV.equals(mode)) {
            validateDev(llm);
        }
    }

    /**
     * dev 档的真实模型前置：端点与 key 必须同时可用；占位值按空值处理。
     *
     * <p>错误文案只点名变量与模式，不回显 key 值本身。
     */
    public static void validateDev(GatewayProperties.Llm llm) {
        if (llm == null) {
            throw new IllegalStateException("SHOPPILOT_LLM_MODE=dev 缺少配置；请配置 SHOPPILOT_LLM_BASE_URL 与 SHOPPILOT_LLM_API_KEY");
        }
        String baseUrl = trim(llm.baseUrl());
        if (baseUrl.isEmpty()) {
            throw new IllegalStateException(
                    "SHOPPILOT_LLM_MODE=dev 要求 SHOPPILOT_LLM_BASE_URL 非空；"
                            + "请配置 OpenAI 兼容端点，或改用 SHOPPILOT_LLM_MODE=demo");
        }
        String apiKey = trim(llm.apiKey());
        if (apiKey.isEmpty() || isPlaceholderCredential(apiKey)) {
            throw new IllegalStateException(
                    "SHOPPILOT_LLM_MODE=dev 要求 SHOPPILOT_LLM_API_KEY 非空且非占位值；"
                            + "请配置真实 key 或改用 SHOPPILOT_LLM_MODE=demo");
        }
    }

    /** 与 .env 模板、bootstrap_env.py 同一口径：空值/空白/占位值都不可作为真实凭据。 */
    public static boolean isPlaceholderCredential(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return normalized.equals(PLACEHOLDER_KEY) || normalized.contains(PLACEHOLDER_PREFIX);
    }

    public static String normalize(String mode) {
        return mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean isSupported(String mode) {
        return DEMO.equals(mode) || PERF.equals(mode) || LOCAL.equals(mode)
                || DEV.equals(mode) || REPLAY.equals(mode);
    }

    private static String displayMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return "(空)";
        }
        return mode.trim();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}

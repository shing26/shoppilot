package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.identity.PlatformOperatorClient;
import com.shoppilot.gateway.web.ApiError;
import com.shoppilot.gateway.web.ApiErrorWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 平台请求的守卫（B15-SP / ADR 0093 / D1）：注册在 {@code /api/v1/support/platform/**}。
 *
 * <p>要求 {@link PlatformContext} 存在（AuthFilter 的平台分支已验签）；每请求经
 * {@link PlatformOperatorClient} 校验 operator status=ACTIVE 且令牌 pv == 服务端 password_version，
 * 5s TTL 短缓存。停用或改密后旧令牌 ≤5 秒内被拒（401，要求重新登录）。
 */
@Component
public class PlatformAuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(PlatformAuthInterceptor.class);

    @Value("${shoppilot.platform.operator-check-ttl-seconds:5}")
    private long checkTtlSeconds = 5;

    private final PlatformOperatorClient client;
    private final ApiErrorWriter errors;
    private final Map<String, Cached> checked = new ConcurrentHashMap<>();

    private record Cached(Instant at, boolean valid) {
        boolean fresh(long ttlSeconds) {
            return at.plusSeconds(ttlSeconds).isAfter(Instant.now());
        }
    }

    public PlatformAuthInterceptor(PlatformOperatorClient client, ApiErrorWriter errors) {
        this.client = client;
        this.errors = errors;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!PlatformContext.present()) {
            errors.write(response, HttpServletResponse.SC_UNAUTHORIZED, ApiError.UNAUTHORIZED,
                    "invalid or expired platform token");
            return false;
        }
        PlatformContext.Identity identity = PlatformContext.current();
        Cached cached = checked.get(identity.operatorId());
        boolean valid;
        if (cached != null && cached.fresh(checkTtlSeconds)) {
            valid = cached.valid();
        } else {
            valid = verifyWithServer(identity);
            checked.put(identity.operatorId(), new Cached(Instant.now(), valid));
        }
        if (!valid) {
            // 校验失败立即失效本实例缓存，避免停用后仍被 TTL 内的旧 positive 放行。
            checked.remove(identity.operatorId());
            errors.write(response, HttpServletResponse.SC_UNAUTHORIZED, ApiError.UNAUTHORIZED,
                    "平台账号已停用或口令已变更，请重新登录");
            return false;
        }
        return true;
    }

    private boolean verifyWithServer(PlatformContext.Identity identity) {
        PlatformOperatorClient.Result result = client.operator(identity.operatorId());
        if (!result.ok() || result.body() == null) {
            log.warn("平台 operator 状态校验失败 operator={} status={}", identity.username(), result.status());
            return false;
        }
        JsonNode body = result.body();
        boolean active = "ACTIVE".equals(body.path("status").asText());
        int serverPv = body.path("passwordVersion").asInt(0);
        return active && serverPv == identity.passwordVersion();
    }
}

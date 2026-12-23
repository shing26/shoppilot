package com.shoppilot.gateway.memory;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 订单归属守卫（AC-MEM-1）：工具执行前向 biz-mock 的买家只读入口确认订单属于当前
 * {@code (tenant, customer)}。
 *
 * <p>复用已有 {@code GET /api/orders/mine/{orderNo}}：200 表示属于当前买家，404 表示不存在或不属于
 * 当前买家（两者回同一个响应，避免越权探测）。其它错误按 fail-closed 处理，不发起业务工具调用。
 */
@Component
public class OrderOwnershipGuard {

    private static final Logger log = LoggerFactory.getLogger(OrderOwnershipGuard.class);
    private static final Duration CACHE_TTL = Duration.ofSeconds(30);

    private final HttpClient http;
    private final GatewayProperties.BizMock config;
    private final StringRedisTemplate redis;

    public OrderOwnershipGuard(HttpClient http, GatewayProperties properties, StringRedisTemplate redis) {
        this.http = http;
        this.config = properties.bizmock();
        this.redis = redis;
    }

    public boolean owns(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return false;
        }
        String key = null;
        try {
            if (!TenantContext.present()) {
                return false;
            }
            TenantContext.Identity identity = TenantContext.current();
            if (identity.customerId() == null || identity.customerId().isBlank()) {
                return false;
            }
            key = "shoppilot:order-ownership:" + identity.tenantId() + ":" + identity.customerId()
                    + ":" + orderNo;
            String cached = redis == null ? null : redis.opsForValue().get(key);
            if ("YES".equals(cached)) {
                return true;
            }
            if ("NO".equals(cached)) {
                return false;
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(
                            config.baseUrl() + "/api/orders/mine/"
                                    + URLEncoder.encode(orderNo.trim(), StandardCharsets.UTF_8)))
                    .timeout(config.readTimeout())
                    .header("X-Internal-Token", config.internalToken())
                    .header("X-Tenant-Id", identity.tenantId())
                    .header("X-Customer-Id", identity.customerId())
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            boolean owned = response.statusCode() == 200;
            if (response.statusCode() == 200 || response.statusCode() == 404) {
                try {
                    if (redis != null) {
                        redis.opsForValue().set(key, owned ? "YES" : "NO", CACHE_TTL);
                    }
                } catch (RuntimeException ignored) {
                    // 缓存失败不影响本次判定
                }
            } else {
                log.warn("订单归属校验返回异常状态 status={} orderNo={}", response.statusCode(), orderNo);
            }
            return owned;
        } catch (Exception failure) {
            log.warn("订单归属校验失败，按不归属处理: {}", failure.getMessage());
            return false;
        }
    }
}

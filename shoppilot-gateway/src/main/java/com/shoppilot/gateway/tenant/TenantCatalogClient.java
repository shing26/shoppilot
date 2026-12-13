package com.shoppilot.gateway.tenant;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import com.shoppilot.tool.tenant.TenantView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 网关 → biz-mock 的租户目录（B15-SP / ADR 0093 / D2，唯一写源在 biz-mock）。
 *
 * <p>5s TTL + 写后本实例主动失效；跨实例 ≤5s。读路径 biz-mock 不可达时**不回退静态副本**
 * （D2 fail-closed）：调用方据此回 502/503，而不是 fail-open。
 *
 * <p>本地缓存是进程内实例状态；TTL 边界与「owner D2 已接受 502/503」写入 EVIDENCE。
 */
@Component
public class TenantCatalogClient {

    private static final Logger log = LoggerFactory.getLogger(TenantCatalogClient.class);

    @Value("${shoppilot.tenant-catalog.ttl-seconds:5}")
    private long ttlSeconds = 5;

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;

    private final AtomicReference<Cached<List<TenantView>>> fullCache = new AtomicReference<>();
    private final AtomicReference<Cached<List<TenantCatalogEntry>>> publicCache = new AtomicReference<>();

    /** 不可达哨兵：目录不可达时抛这个，绝不当成「空目录」。 */
    public static class Unavailable extends RuntimeException {
        public Unavailable() {
            super("租户目录不可达");
        }
    }

    private record Cached<T>(Instant at, T value) {
    }

    public TenantCatalogClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
    }

    /** 写后本实例主动失效；其它实例靠 5s TTL。 */
    public void invalidate() {
        fullCache.set(null);
        publicCache.set(null);
    }

    /** 全量目录：5s TTL，含 DRAFT/DISABLED，供平台列表/资料/限流/域解析。 */
    public List<TenantView> full() {
        Cached<List<TenantView>> cached = fullCache.get();
        if (cached != null && cached.at().plusSeconds(ttlSeconds).isAfter(Instant.now())) {
            return cached.value();
        }
        String body = get("/api/admin/tenants/catalog/full");
        try {
            List<TenantView> value = mapper.readValue(body, new TypeReference<>() {
            });
            fullCache.set(new Cached<>(Instant.now(), value));
            return value;
        } catch (Exception unparsable) {
            throw new Unavailable();
        }
    }

    /** 公共目录：只含 ACTIVE，匿名可读；不可达抛 {@link Unavailable}（→502，无静态回退）。 */
    public List<TenantCatalogEntry> catalog() {
        Cached<List<TenantCatalogEntry>> cached = publicCache.get();
        if (cached != null && cached.at().plusSeconds(ttlSeconds).isAfter(Instant.now())) {
            return cached.value();
        }
        String body = get("/api/admin/tenants/catalog");
        try {
            List<TenantCatalogEntry> value = mapper.readValue(body, new TypeReference<>() {
            });
            publicCache.set(new Cached<>(Instant.now(), value));
            return value;
        } catch (Exception unparsable) {
            throw new Unavailable();
        }
    }

    /** 单店读数：从全量目录查；ACTIVE 才视为可见。 */
    public Optional<TenantView> active(String tenantId) {
        return full().stream().filter(t -> t.tenantId().equals(tenantId) && "ACTIVE".equals(t.status())).findFirst();
    }

    /** 限流/域/资料用：从全量目录查任意状态（调用方自己判状态）。 */
    public Optional<TenantView> any(String tenantId) {
        return full().stream().filter(t -> t.tenantId().equals(tenantId)).findFirst();
    }

    private String get(String path) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("X-Internal-Token", config.internalToken())
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new Unavailable();
            }
            return response.body();
        } catch (Unavailable unavailable) {
            throw unavailable;
        } catch (Exception failure) {
            log.warn("租户目录不可达 path={} error={}", path, failure.getMessage());
            throw new Unavailable();
        }
    }
}

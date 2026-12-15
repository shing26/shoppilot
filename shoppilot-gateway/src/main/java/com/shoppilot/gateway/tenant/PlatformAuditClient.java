package com.shoppilot.gateway.tenant;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.tool.audit.PlatformAuditView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

/** 网关 → biz-mock 的平台审计账本读取（B15-SP / ADR 0093）。 */
@Component
public class PlatformAuditClient {

    private static final Logger log = LoggerFactory.getLogger(PlatformAuditClient.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;

    public PlatformAuditClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
    }

    /** 三参重载保留给既有调用：等价于 objectId 为空。 */
    public List<PlatformAuditView> recent(String action, String operator, int limit) {
        return recent(action, operator, null, limit);
    }

    /** 不可达抛异常，调用方回 502（fail-closed）。 */
    public List<PlatformAuditView> recent(String action, String operator, String objectId, int limit) {
        try {
            StringBuilder path = new StringBuilder("/api/platform/audit?limit=").append(limit);
            if (action != null && !action.isBlank()) {
                path.append("&action=").append(java.net.URLEncoder.encode(action, java.nio.charset.StandardCharsets.UTF_8));
            }
            if (operator != null && !operator.isBlank()) {
                path.append("&operator=").append(java.net.URLEncoder.encode(operator, java.nio.charset.StandardCharsets.UTF_8));
            }
            if (objectId != null && !objectId.isBlank()) {
                path.append("&objectId=").append(java.net.URLEncoder.encode(objectId, java.nio.charset.StandardCharsets.UTF_8));
            }
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("X-Internal-Token", config.internalToken())
                    .GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException("平台审计不可达 " + response.statusCode());
            }
            return mapper.readValue(response.body(), new TypeReference<>() {
            });
        } catch (Exception unavailable) {
            log.warn("平台审计不可达 error={}", unavailable.getMessage());
            throw new TenantCatalogClient.Unavailable();
        }
    }
}

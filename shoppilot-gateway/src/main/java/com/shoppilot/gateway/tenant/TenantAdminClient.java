package com.shoppilot.gateway.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.StaffAccountCreateRequest;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * 网关 → biz-mock 的平台租户写与员工/激活调用（B15-SP / ADR 0093）。
 *
 * <p>写路径 fail-closed：下游不可达返回 status=0，不写任何本地文件/缓存。
 * 所有平台业务写都带具名 operator（X-Actor + X-Actor-Authenticated=true），不带 ops token。
 */
@Component
public class TenantAdminClient {

    private static final Logger log = LoggerFactory.getLogger(TenantAdminClient.class);

    public record Result(int status, JsonNode body, String message, String code, Long retryAfter) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;
    private final TenantCatalogClient catalog;

    public TenantAdminClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties,
                             TenantCatalogClient catalog) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
        this.catalog = catalog;
    }

    public Result create(TenantCreateRequest request, String actor) {
        Result result = post("/api/admin/tenants", request, null, actor);
        if (result.ok()) {
            catalog.invalidate();
        }
        return result;
    }

    /** 事务失败测试缝：注入下游失败，验平台侧 502 + 零副作用。 */
    public Result createFail(TenantCreateRequest request, String actor) {
        return post("/api/admin/tenants/fail", request, null, actor);
    }

    public Result setStatus(String tenantId, TenantStatusRequest request, String actor) {
        Result result = post("/api/admin/tenants/" + tenantId + "/status", request, null, actor);
        if (result.ok()) {
            catalog.invalidate();
        }
        return result;
    }

    public Result staff(String tenantId) {
        return call("/api/identity/accounts", null, tenantId, null, "GET");
    }

    public Result createStaff(String tenantId, StaffAccountCreateRequest request, String actor) {
        return post("/api/identity/accounts", request, tenantId, actor);
    }

    public Result reissue(String tenantId, String accountId, String actor) {
        return post("/api/identity/accounts/" + accountId + "/activation?tenantId=" + tenantId,
                java.util.Map.of(), tenantId, actor);
    }

    public Result activate(AccountActivationRequest request) {
        // 激活由一次性邀请码驱动，无已验签租户身份；账号 username 作为 actor 由 biz-mock 内部确定。
        return post("/api/identity/activate", request, request.tenantId(), null);
    }

    public Result platformReissue(String tenantId, String accountId, String actor) {
        return reissue(tenantId, accountId, actor);
    }

    private Result post(String path, Object body, String tenantId, String actor) {
        return call(path, body, tenantId, actor, "POST");
    }

    private Result call(String path, Object body, String tenantId, String actor, String method) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken());
            if (tenantId != null && !tenantId.isBlank()) {
                builder.header("X-Tenant-Id", tenantId);
            }
            if (actor != null && !actor.isBlank()) {
                builder.header("X-Actor", actor);
                builder.header("X-Actor-Authenticated", "true");
            }
            HttpRequest request = "GET".equals(method)
                    ? builder.GET().build()
                    : builder.POST(HttpRequest.BodyPublishers.ofString(
                            body == null ? "{}" : mapper.writeValueAsString(body))).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = parse(response.body());
            return new Result(response.statusCode(), parsed, messageOf(parsed), codeOf(parsed),
                    response.headers().firstValue("Retry-After").map(v -> {
                        try { return Long.parseLong(v.trim()); } catch (Exception e) { return null; }
                    }).orElse(null));
        } catch (Exception unavailable) {
            log.warn("平台租户写不可达 path={} error={}", path, unavailable.getMessage());
            return new Result(0, null, "业务系统不可达", null, null);
        }
    }

    private JsonNode parse(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception unparsable) {
            return null;
        }
    }

    private String messageOf(JsonNode node) {
        if (node == null) return "请求被拒绝";
        String message = node.path("message").asText("");
        return message.isBlank() ? "请求被拒绝" : message;
    }

    private String codeOf(JsonNode node) {
        if (node == null) return null;
        String code = node.path("code").asText("");
        return code.isBlank() ? null : code;
    }
}

package com.shoppilot.gateway.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.tool.identity.PlatformBootstrapRequest;
import com.shoppilot.tool.identity.PlatformLoginRequest;
import com.shoppilot.tool.identity.PlatformOperatorView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * 网关 → biz-mock 的平台身份调用（B15-SP / ADR 0093）。
 *
 * <p>与 {@link IdentityClient} 同形：不套工具熔断语义，失败翻译成给人看的一句话。
 * ops token 只在 bootstrap 时作为「可建首个账号」的信号传给 biz-mock；此后平台业务写
 * 一律带具名 operator（经 X-Actor / X-Actor-Authenticated），ops token 不再出现。
 */
@Component
public class PlatformOperatorClient {

    private static final Logger log = LoggerFactory.getLogger(PlatformOperatorClient.class);

    /** 一次调用的结果；status=0 表示下游不可达。 */
    public record Result(int status, JsonNode body, String message, String code, Long retryAfter) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;

    public PlatformOperatorClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
    }

    /** bootstrap：ops token 由调用方校验，转给 biz-mock 作为一次性建号信号。 */
    public Result bootstrap(PlatformBootstrapRequest request, String opsToken) {
        return call("/api/platform-bootstrap", request, null, opsToken, null, false, "POST");
    }

    public Result login(PlatformLoginRequest request) {
        return call("/api/platform/auth/login", request, null, null, null, false, "POST");
    }

    /** 回读 operator：平台拦截器每请求短 TTL 校验 status/pv。 */
    public Result operator(String operatorId) {
        return call("/api/platform/operators/" + operatorId, null, null, null, null, true, "GET");
    }

    public Result setStatus(String operatorId, boolean active, String actor) {
        return call("/api/platform/operators/" + operatorId + "/status", Map.of("active", active),
                null, null, actor, true, "POST");
    }

    public Result changePassword(String operatorId, String newPassword, String actor) {
        return call("/api/platform/operators/" + operatorId + "/password", Map.of("newPassword", newPassword),
                null, null, actor, true, "POST");
    }

    public Result audit(String action, String operator, int limit) {
        StringBuilder path = new StringBuilder("/api/platform/audit?limit=").append(limit);
        if (action != null && !action.isBlank()) {
            path.append("&action=").append(java.net.URLEncoder.encode(action, java.nio.charset.StandardCharsets.UTF_8));
        }
        if (operator != null && !operator.isBlank()) {
            path.append("&operator=").append(java.net.URLEncoder.encode(operator, java.nio.charset.StandardCharsets.UTF_8));
        }
        return call(path.toString(), null, null, null, null, true, "GET");
    }

    private Result call(String path, Object body, String tenantId, String opsToken,
                        String actor, boolean authenticated, String method) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken());
            if (tenantId != null) {
                builder.header("X-Tenant-Id", tenantId);
            }
            // bootstrap 的 ops token 只在这一个请求里出现，之后所有平台业务写都不带它。
            if (opsToken != null) {
                builder.header("X-Ops-Token", opsToken);
            }
            if (actor != null) {
                builder.header("X-Actor", actor);
                builder.header("X-Actor-Authenticated", String.valueOf(authenticated));
            }
            HttpRequest request = "GET".equals(method)
                    ? builder.GET().build()
                    : builder.POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode parsed = parse(response.body());
            return new Result(response.statusCode(), parsed, messageOf(parsed), codeOf(parsed),
                    retryAfterOf(response));
        } catch (Exception unavailable) {
            log.warn("平台身份域不可达 path={} error={}", path, unavailable.getMessage());
            return new Result(0, null, "平台身份服务不可达", null, null);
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

    private static Long retryAfterOf(HttpResponse<String> response) {
        return response.headers().firstValue("Retry-After")
                .map(value -> {
                    try {
                        return Long.parseLong(value.trim());
                    } catch (NumberFormatException notSeconds) {
                        return null;
                    }
                })
                .orElse(null);
    }
}

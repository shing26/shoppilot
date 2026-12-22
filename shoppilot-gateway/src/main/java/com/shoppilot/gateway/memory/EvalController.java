package com.shoppilot.gateway.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.audit.ActorHeaders;
import com.shoppilot.tool.identity.UserRole;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;

/**
 * 评测专用代理（AC-MEM-1）：只做复位、outbox/审计只读查询与摘要故障注入，不参与业务判定。
 *
 * <p>平台级守卫（{@code OpsAuthorizationInterceptor.EVAL_PREFIX}）要求 {@code X-Ops-Token}，
 * 与既有平台动作面一致；控制器内再要求已验签的坐席/管理员身份。所有下游调用使用网关内部的
 * {@code X-Internal-Token}，不下发到浏览器；查询按已验签的 {@code TenantContext} 透传租户，
 * 不返回其他租户行。
 */
@RestController
@RequestMapping("/api/v1/support/ops/eval")
public class EvalController {

    private static final Logger log = LoggerFactory.getLogger(EvalController.class);

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties properties;
    private final ConversationMemoryService memory;

    public EvalController(HttpClient http, ObjectMapper mapper, GatewayProperties properties,
                          ConversationMemoryService memory) {
        this.http = http;
        this.mapper = mapper;
        this.properties = properties;
        this.memory = memory;
    }

    @PostMapping("/reset")
    public ResponseEntity<String> reset() {
        if (!staff()) {
            return denied();
        }
        return proxy("POST", "/api/admin/eval/reset", null);
    }

    @GetMapping("/refund-outbox")
    public ResponseEntity<String> refundOutbox(@RequestParam(required = false) String orderNo) {
        if (!staff()) {
            return denied();
        }
        String query = orderNo == null || orderNo.isBlank() ? ""
                : "?orderNo=" + enc(orderNo);
        return proxy("GET", "/api/admin/eval/refund-outbox" + query, null);
    }

    @GetMapping("/audit")
    public ResponseEntity<String> audit(@RequestParam(required = false) String action,
                                        @RequestParam(required = false) String objectId,
                                        @RequestParam(defaultValue = "100") int limit) {
        if (!staff()) {
            return denied();
        }
        StringBuilder query = new StringBuilder();
        if (action != null && !action.isBlank()) {
            query.append(query.isEmpty() ? '?' : '&').append("action=").append(enc(action));
        }
        if (objectId != null && !objectId.isBlank()) {
            query.append(query.isEmpty() ? '?' : '&').append("objectId=").append(enc(objectId));
        }
        query.append(query.isEmpty() ? '?' : '&').append("limit=").append(Math.max(1, Math.min(limit, 200)));
        return proxy("GET", "/api/audit" + query, null);
    }

    @PostMapping("/summary-fault")
    public ResponseEntity<?> summaryFault(@RequestBody FaultRequest request) {
        if (!staff()) {
            return denied();
        }
        TenantContext.Identity identity = TenantContext.current();
        if (request == null || !identity.tenantId().equals(request.tenantId())
                || blank(request.customerId()) || blank(request.conversationId())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(java.util.Map.of("code", "role.denied", "message", "只能为当前租户的会话注入摘要故障"));
        }
        memory.setSummaryFault(identity.tenantId(), request.customerId(), request.conversationId(),
                request.enabled());
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", request.enabled());
        body.put("conversationId", request.conversationId());
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<String> proxy(String method, String path, String body) {
        try {
            GatewayProperties.BizMock config = properties.bizmock();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken());
            if (TenantContext.present()) {
                TenantContext.Identity identity = TenantContext.current();
                builder.header("X-Tenant-Id", identity.tenantId());
                builder.header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId());
                String actor = identity.actor();
                if (actor != null && !actor.isBlank()) {
                    builder.header(ActorHeaders.ACTOR, actor);
                    builder.header(ActorHeaders.ACTOR_AUTHENTICATED, "true");
                }
            }
            builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(response.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(response.body());
        } catch (Exception failure) {
            log.warn("评测代理失败 path={}: {}", path, failure.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"code\":\"downstream.unreachable\",\"message\":\"业务中台不可达\"}");
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static boolean staff() {
        if (!TenantContext.present()) {
            return false;
        }
        UserRole role = TenantContext.current().role();
        return role == UserRole.AGENT || role == UserRole.ADMIN;
    }

    private static ResponseEntity<String> denied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"code\":\"role.denied\",\"message\":\"该功能需要坐席或管理员账号\"}");
    }

    public record FaultRequest(String tenantId, String customerId, String conversationId, boolean enabled) {
    }
}

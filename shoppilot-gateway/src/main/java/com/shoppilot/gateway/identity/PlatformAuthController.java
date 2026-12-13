package com.shoppilot.gateway.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.OpsAccess;
import com.shoppilot.gateway.web.ApiError;
import com.shoppilot.gateway.web.ApiErrorWriter;
import com.shoppilot.tool.identity.PlatformBootstrapRequest;
import com.shoppilot.tool.identity.PlatformLoginRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 平台账号的公开入口（B15-SP / ADR 0093）：bootstrap 与 login。
 *
 * <p>{@code /auth/} 被 AuthFilter 整体放行（登录页拿不到令牌），端点自己校验凭证：
 * bootstrap 凭 X-Ops-Token（仅此一次），login 凭 operator 用户名 + 口令。
 * 成功签发平台令牌（scope=PLATFORM，无 tid/cid），令牌只放内存。
 */
@RestController
public class PlatformAuthController {

    private final PlatformOperatorClient client;
    private final JwtService jwtService;
    private final ApiErrorWriter errors;
    private final GatewayProperties properties;

    @Autowired
    public PlatformAuthController(PlatformOperatorClient client, JwtService jwtService,
                                  ApiErrorWriter errors, GatewayProperties properties) {
        this.client = client;
        this.jwtService = jwtService;
        this.errors = errors;
        this.properties = properties;
    }

    /** 一次性 bootstrap：表空 + ops token 有效 → 201；表非空 → 409；ops 无效 → 403。 */
    @PostMapping("/auth/platform-bootstrap")
    public ResponseEntity<?> bootstrap(@RequestBody PlatformBootstrapRequest request,
                                       @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        GatewayProperties.Ops ops = properties.ops();
        OpsAccess access = OpsAccess.evaluate(ops.enabled(), ops.token(), opsToken);
        if (!access.allowed()) {
            return errors.entity(HttpStatus.FORBIDDEN.value(), access.code(), access.message());
        }
        PlatformOperatorClient.Result result = client.bootstrap(request, opsToken);
        return translate(result, HttpStatus.CREATED, "platform.bootstrap");
    }

    /** 平台登录：operator 用户名 + 口令 → 平台令牌（不含 tid）。 */
    @PostMapping("/auth/platform/login")
    public ResponseEntity<?> login(@RequestBody PlatformLoginRequest request) {
        PlatformOperatorClient.Result result = client.login(request);
        if (!result.ok()) {
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
            if (result.retryAfter() != null) {
                builder.header("Retry-After", String.valueOf(result.retryAfter()));
            }
            return builder.body(new ApiError(result.status() == 429 ? "platform.login_locked" : ApiError.UNAUTHORIZED,
                    result.message(), com.shoppilot.gateway.identity.RequestTrace.traceId()));
        }
        JsonNode account = result.body();
        String operatorId = account.path("id").asText();
        String username = account.path("username").asText();
        int pv = account.path("passwordVersion").asInt(0);
        String token = jwtService.issuePlatform(operatorId, username, pv);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", token);
        body.put("operatorId", operatorId);
        body.put("username", username);
        body.put("scope", "PLATFORM");
        body.put("expiresInSeconds", jwtService.ttl().toSeconds());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
    }

    private ResponseEntity<?> translate(PlatformOperatorClient.Result result, HttpStatus success, String context) {
        if (result.ok()) {
            return ResponseEntity.status(success).body(result.body());
        }
        if (result.status() == 0) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE, result.message());
        }
        HttpStatus status = HttpStatus.valueOf(result.status());
        return errors.entity(status.value(), status == HttpStatus.CONFLICT ? "platform.already_bootstrapped"
                : (result.code() == null ? ApiError.INVALID_REQUEST : result.code()), result.message());
    }
}

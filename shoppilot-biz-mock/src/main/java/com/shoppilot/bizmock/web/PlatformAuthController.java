package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.service.PlatformAuditService;
import com.shoppilot.bizmock.service.PlatformOperatorService;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.identity.PlatformBootstrapRequest;
import com.shoppilot.tool.identity.PlatformLoginRequest;
import com.shoppilot.tool.identity.PlatformOperatorStatusRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 平台身份与生命周期的内部端点（B15-SP / ADR 0093）。
 *
 * <p>网关是唯一调用方（InternalAuthFilter 已校验内部凭证）。bootstrap 的 ops token 由网关
 * 先验后转成「可以建首个账号」的信号；本服务不接受任何自报 operator 头。
 *
 * <p>路径逐字对齐契约 §4.3：{@code /api/platform-bootstrap}、{@code /api/platform/auth/login}、
 * {@code /api/platform/operators/**}、{@code /api/platform/audit}。
 */
@RestController
public class PlatformAuthController {

    private final PlatformOperatorService operators;
    private final PlatformAuditService audit;

    public PlatformAuthController(PlatformOperatorService operators, PlatformAuditService audit) {
        this.operators = operators;
        this.audit = audit;
    }

    /** 一次性 bootstrap：ops token 已由网关校验，表空则建首个具名账号。 */
    @PostMapping("/api/platform-bootstrap")
    public ResponseEntity<?> bootstrap(@RequestBody PlatformBootstrapRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(
                    operators.bootstrap(request.username(), request.password(), request.displayName()));
        } catch (PlatformOperatorService.AlreadyBootstrapped taken) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", taken.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("message", invalid.getMessage()));
        }
    }

    @PostMapping("/api/platform/auth/login")
    public ResponseEntity<?> login(@RequestBody PlatformLoginRequest request) {
        try {
            return ResponseEntity.ok(operators.authenticate(request.username(), request.password()));
        } catch (PlatformOperatorService.AccountLocked locked) {
            long retryAfter = Math.max(1, java.time.Duration.between(java.time.Instant.now(), locked.until()).toSeconds());
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", String.valueOf(retryAfter))
                    .body(Map.of("message", "尝试次数过多，请稍后再试"));
        } catch (PlatformOperatorService.AccountDisabled | PlatformOperatorService.BadCredentials wrong) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "用户名或口令不对"));
        }
    }

    @GetMapping("/api/platform/operators/{id}")
    public ResponseEntity<?> operator(@PathVariable String id) {
        return operators.findById(id).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "账号不存在")));
    }

    @PostMapping("/api/platform/operators/{id}/status")
    public ResponseEntity<?> status(@PathVariable String id,
                                    @RequestBody PlatformOperatorStatusRequest request,
                                    @RequestHeader(value = "X-Actor", required = false) String actor,
                                    @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(operators.setActive(id, request.active(), named(actor, authenticated)));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("message", invalid.getMessage()));
        }
    }

    @PostMapping("/api/platform/operators/{id}/password")
    public ResponseEntity<?> password(@PathVariable String id,
                                      @RequestBody Map<String, String> body,
                                      @RequestHeader(value = "X-Actor", required = false) String actor,
                                      @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(operators.changePassword(id, body.get("newPassword"), named(actor, authenticated)));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("message", invalid.getMessage()));
        }
    }

    @GetMapping("/api/platform/audit")
    public ResponseEntity<?> audit(@RequestParam(required = false) String action,
                                   @RequestParam(required = false) String operator,
                                   @RequestParam(required = false) String objectId,
                                   @RequestParam(defaultValue = "50") int limit) {
        return ResponseEntity.ok(audit.recent(action, operator, objectId, limit));
    }

    /** op 动作必须具名且 authenticated=true；缺了就拒绝，绝不落 authenticated=false 的假账。 */
    private static Actor named(String actor, String authenticated) {
        if (actor == null || actor.isBlank() || !Boolean.parseBoolean(authenticated)) {
            throw new IllegalArgumentException("平台动作必须具名且 authenticated=true");
        }
        return Actor.authenticated(actor.trim());
    }
}

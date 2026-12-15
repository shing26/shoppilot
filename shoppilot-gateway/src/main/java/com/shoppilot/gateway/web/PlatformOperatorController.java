package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.identity.PlatformOperatorClient;
import com.shoppilot.gateway.tenant.PlatformAuditClient;
import com.shoppilot.tool.identity.PlatformOperatorStatusRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 平台账号 me/status/password 与平台审计转发（B15-SP / ADR 0093）。
 */
@RestController
@RequestMapping("/api/v1/support/platform")
public class PlatformOperatorController {

    private final PlatformOperatorClient client;
    private final PlatformAuditClient audit;
    private final ApiErrorWriter errors;

    public PlatformOperatorController(PlatformOperatorClient client, PlatformAuditClient audit, ApiErrorWriter errors) {
        this.client = client;
        this.audit = audit;
        this.errors = errors;
    }

    @GetMapping("/operators/me")
    public ResponseEntity<?> me() {
        PlatformContext.Identity identity = PlatformContext.current();
        PlatformOperatorClient.Result result = client.operator(identity.operatorId());
        if (!result.ok()) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE, result.message());
        }
        return ResponseEntity.ok(result.body());
    }

    @PostMapping("/operators/{id}/status")
    public ResponseEntity<?> status(@PathVariable String id, @RequestBody PlatformOperatorStatusRequest request) {
        return write(client.setStatus(id, request.active(), PlatformContext.current().username()));
    }

    @PostMapping("/operators/{id}/password")
    public ResponseEntity<?> password(@PathVariable String id, @RequestBody java.util.Map<String, String> body) {
        return write(client.changePassword(id, body.get("newPassword"), PlatformContext.current().username()));
    }

    @GetMapping("/audit")
    public ResponseEntity<?> audit(@RequestParam(required = false) String action,
                                   @RequestParam(required = false) String operator,
                                   @RequestParam(required = false) String objectId,
                                   @RequestParam(defaultValue = "50") int limit) {
        try {
            return ResponseEntity.ok(objectId != null && !objectId.isBlank()
                    ? audit.recent(action, operator, objectId, limit)
                    : audit.recent(action, operator, limit));
        } catch (RuntimeException unavailable) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "平台审计不可达");
        }
    }

    private ResponseEntity<?> write(PlatformOperatorClient.Result result) {
        if (result.ok()) {
            return ResponseEntity.ok(result.body());
        }
        if (result.status() == 0) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE, result.message());
        }
        HttpStatus status = HttpStatus.valueOf(result.status());
        return errors.entity(status.value(), result.code() == null ? ApiError.INVALID_REQUEST : result.code(),
                result.message());
    }
}

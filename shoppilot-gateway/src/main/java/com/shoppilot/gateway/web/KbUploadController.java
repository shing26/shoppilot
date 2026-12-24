package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.OpsAccess;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.KbUploadException;
import com.shoppilot.gateway.knowledge.KbUploadParser;
import com.shoppilot.gateway.knowledge.KbUploadService;
import com.shoppilot.tool.identity.UserRole;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.function.Supplier;

/**
 * AC-KB-1：`/api/v1/support/ops/knowledge/uploads/**`。
 *
 * <p>`OpsAuthorizationInterceptor` 是第一道守卫；控制器再判一次与 OpsController 相同的
 * 「员工或有效 X-Ops-Token」取或，保证 standalone MVC 测试和运行时同口径。租户从不读
 * query/body/普通头，始终取自已验证的 {@link TenantContext}。
 */
@RestController
@RequestMapping("/api/v1/support/ops/knowledge/uploads")
public class KbUploadController {

    private final KbUploadService service;
    private final GatewayProperties properties;
    private final ApiErrorWriter errors;
    private final ObjectMapper mapper;

    public KbUploadController(KbUploadService service, GatewayProperties properties,
                              ApiErrorWriter errors, ObjectMapper mapper) {
        this.service = service;
        this.properties = properties;
        this.errors = errors;
        this.mapper = mapper;
    }

    @PostMapping
    public ResponseEntity<?> upload(
            @RequestParam(value = "fileName", required = false) String fileName,
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "intent", required = false) String intent,
            @RequestParam(value = "domain", required = false) String domain,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken,
            HttpServletRequest request) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> {
            byte[] raw = readRequestBody(request);
            return ResponseEntity.ok(service.create(fileName, raw, title, intent, domain));
        });
    }

    @GetMapping
    public ResponseEntity<?> list(
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> ResponseEntity.ok(service.list()));
    }

    @GetMapping("/trace")
    public ResponseEntity<?> trace(
            @RequestParam(value = "ruleId", required = false) String ruleId,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> ResponseEntity.ok(service.trace(ruleId)));
    }

    @GetMapping("/{batchId}")
    public ResponseEntity<?> get(
            @PathVariable String batchId,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> ResponseEntity.ok(service.get(batchId)));
    }

    @PostMapping("/{batchId}/publish")
    public ResponseEntity<?> publish(
            @PathVariable String batchId,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> ResponseEntity.ok(service.publish(batchId)));
    }

    @PostMapping("/{batchId}/rollback")
    public ResponseEntity<?> rollback(
            @PathVariable String batchId,
            @RequestHeader(value = "X-Ops-Token", required = false) String opsToken) {
        ResponseEntity<?> denied = guard(opsToken);
        if (denied != null) {
            return denied;
        }
        return run(() -> ResponseEntity.ok(service.rollback(batchId)));
    }

    private ResponseEntity<?> run(Supplier<ResponseEntity<?>> action) {
        try {
            return action.get();
        } catch (KbUploadException failure) {
            if (failure.downstream()) {
                return downstream(failure.status(), failure.code());
            }
            return errors.entity(failure.status(), failure.code(), failure.getMessage());
        } catch (IllegalArgumentException invalid) {
            return errors.entity(400, ApiError.INVALID_REQUEST,
                    invalid.getMessage() == null ? "请求参数不合法" : invalid.getMessage());
        }
    }

    private ResponseEntity<?> guard(String opsToken) {
        OpsAccess access = OpsAccess.evaluate(properties.ops().enabled(), properties.ops().token(), opsToken);
        if (access.allowed() || staff()) {
            return null;
        }
        if (access == OpsAccess.DISABLED) {
            return errors.entity(403, access.code(), access.message());
        }
        return errors.entity(403, "role.denied", "知识上传需要坐席、管理员或运维凭证");
    }

    private static boolean staff() {
        if (!TenantContext.present()) {
            return false;
        }
        UserRole role = TenantContext.current().role();
        return role == UserRole.AGENT || role == UserRole.ADMIN;
    }

    private byte[] readRequestBody(HttpServletRequest request) {
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = request.getInputStream().read(buffer)) != -1) {
                total += read;
                if (total > KbUploadParser.MAX_BYTES) {
                    throw new KbUploadException(413, "kb.upload.too_large", "上传文件超过 1 MiB");
                }
                output.write(buffer, 0, read);
            }
            return output.toByteArray();
        } catch (IOException failure) {
            throw new KbUploadException(400, ApiError.INVALID_REQUEST, "读取上传内容失败");
        }
    }

    private ResponseEntity<String> downstream(int status, String code) {
        try {
            return ResponseEntity.status(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(mapper.writeValueAsString(Map.of("error", code)));
        } catch (Exception impossible) {
            return ResponseEntity.status(status)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"error\":\"upload.conflict\"}");
        }
    }
}

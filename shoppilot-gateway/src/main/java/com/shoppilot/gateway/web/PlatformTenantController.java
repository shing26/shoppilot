package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.tenant.TenantAdminClient;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 平台建店/启停/列表与重发邀请码（B15-SP / ADR 0093）。
 *
 * <p>挂 {@code /api/v1/support/platform/**}：AuthFilter 只认平台令牌，WebMvcConfig 的平台
 * 拦截器校验 operator 状态/pv。所有写都带具名 operator（PlatformContext.username），
 * 不读 ops token、不读自报头。下游不可达 → 502，零本地副作用。
 */
@RestController
@RequestMapping("/api/v1/support/platform")
public class PlatformTenantController {

    private final TenantAdminClient admin;
    private final TenantCatalogClient catalog;
    private final ApiErrorWriter errors;

    public PlatformTenantController(TenantAdminClient admin, TenantCatalogClient catalog, ApiErrorWriter errors) {
        this.admin = admin;
        this.catalog = catalog;
        this.errors = errors;
    }

    @GetMapping("/tenants")
    public ResponseEntity<?> tenants() {
        try {
            return ResponseEntity.ok(catalog.full());
        } catch (TenantCatalogClient.Unavailable unavailable) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    unavailable.getMessage());
        }
    }

    @PostMapping("/tenants")
    public ResponseEntity<?> create(@RequestBody TenantCreateRequest request) {
        return write(admin.create(request, actor()));
    }

    /** 事务失败测试缝：主要给演示脚本的「biz-mock 不可达零副作用」路径使用。 */
    @PostMapping("/tenants/fail")
    public ResponseEntity<?> createFail(@RequestBody TenantCreateRequest request) {
        return write(admin.createFail(request, actor()));
    }

    @PostMapping("/tenants/{tenantId}/status")
    public ResponseEntity<?> status(@PathVariable String tenantId, @RequestBody TenantStatusRequest request) {
        return write(admin.setStatus(tenantId, request, actor()));
    }

    /** 重发首管理员/员工邀请码（旧码立即失效）。 */
    @PostMapping("/tenants/{tenantId}/accounts/{accountId}/activation")
    public ResponseEntity<?> reissue(@PathVariable String tenantId, @PathVariable String accountId) {
        return write(admin.platformReissue(tenantId, accountId, actor()));
    }

    private ResponseEntity<?> write(TenantAdminClient.Result result) {
        if (result.ok()) {
            return ResponseEntity.status(HttpStatus.CREATED.value() == result.status()
                    ? HttpStatus.CREATED : HttpStatus.OK).body(result.body());
        }
        if (result.status() == 0) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE, result.message());
        }
        HttpStatus status = HttpStatus.valueOf(result.status());
        return errors.entity(status.value(), result.code() == null ? ApiError.INVALID_REQUEST : result.code(),
                result.message());
    }

    private static String actor() {
        return PlatformContext.current().username();
    }
}

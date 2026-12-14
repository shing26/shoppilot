package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.service.AccountActivationService;
import com.shoppilot.bizmock.service.PlatformOperatorService;
import com.shoppilot.bizmock.service.TenantCatalogService;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.ActivationTicket;
import com.shoppilot.tool.identity.StaffAccountCreateRequest;
import com.shoppilot.tool.identity.StaffAccountView;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import com.shoppilot.tool.tenant.TenantView;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 租户目录内部端点（B15-SP / ADR 0093 / D2）。
 *
 * <p>{@code /api/admin/tenants/catalog} 是公共目录与网关 5s 缓存的唯一读源；
 * 平台建店/启停的内部写端点也在这里（不挂 /ops/tenants，不改既有 GET 行为）。
 */
@RestController
public class TenantAdminController {

    private final TenantCatalogService catalog;
    private final AccountActivationService activation;

    public TenantAdminController(TenantCatalogService catalog, AccountActivationService activation) {
        this.catalog = catalog;
        this.activation = activation;
    }

    /** 公共目录：只含 ACTIVE 三格。网关匿名读，内部凭证由 InternalAuthFilter 校验。 */
    @GetMapping("/api/admin/tenants/catalog")
    public List<TenantCatalogEntry> catalog() {
        return catalog.catalog();
    }

    /** 平台写目录读：全部状态（网关 TenantCatalogClient 用于店名/域/配额/状态）。 */
    @GetMapping("/api/admin/tenants/catalog/full")
    public List<TenantView> fullCatalog() {
        return catalog.listForPlatform();
    }

    /** 单店资料（内部）：目录不可达由网关判 502；非 ACTIVE 回 404。 */
    @GetMapping("/api/admin/tenants/profile/{tenantId}")
    public ResponseEntity<?> profile(@PathVariable String tenantId) {
        return catalog.profile(tenantId).<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("message", "店铺不存在或未启用")));
    }

    @PostMapping("/api/admin/tenants")
    public ResponseEntity<?> create(@RequestBody TenantCreateRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(catalog.create(request));
        } catch (TenantCatalogService.TenantExists exists) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("code", "tenant.exists", "message", exists.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "invalid_request", "message", invalid.getMessage()));
        }
    }

    /** 事务失败测试缝：注入失败后五处全回滚（契约 AC2）。 */
    @PostMapping("/api/admin/tenants/fail")
    public ResponseEntity<?> createFail(@RequestBody TenantCreateRequest request) {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(catalog.createWithFailure(request));
        } catch (TenantCatalogService.TenantExists exists) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("code", "tenant.exists", "message", exists.getMessage()));
        } catch (RuntimeException injected) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("code", "downstream.unreachable", "message", "租户写事务失败"));
        }
    }

    @PostMapping("/api/admin/tenants/{tenantId}/status")
    public ResponseEntity<?> status(@PathVariable String tenantId, @RequestBody TenantStatusRequest request) {
        try {
            return ResponseEntity.ok(catalog.setStatus(tenantId, request));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest()
                    .body(Map.of("code", "invalid_request", "message", invalid.getMessage()));
        }
    }

    // ---- 员工与激活（D3）：租户 ADMIN 的员工端点在 /api/identity 下 ----

    @GetMapping("/api/identity/accounts")
    public List<StaffAccountView> staff() {
        return activation.listStaff();
    }

    @PostMapping("/api/identity/accounts")
    public ResponseEntity<?> createStaff(@RequestBody StaffAccountCreateRequest request) {
        try {
            AccountActivationService.CreatedStaffAccount created = activation.createAgent(request);
            StaffAccountView account = created.account();
            // AC6：201 必须回一次性邀请码；明文只在本次响应出现，库里只存哈希，不写日志/审计。
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("accountId", account.accountId());
            body.put("tenantId", account.tenantId());
            body.put("username", account.username());
            body.put("role", account.role());
            body.put("displayName", account.displayName());
            body.put("active", account.active());
            body.put("pendingActivation", account.pendingActivation());
            body.put("code", created.ticket().code());
            body.put("expiresAt", created.ticket().expiresAt().toString());
            return ResponseEntity.status(HttpStatus.CREATED).body(body);
        } catch (IllegalStateException taken) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("message", taken.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("message", invalid.getMessage()));
        }
    }

    /** 重发首管理员/员工邀请码：旧码立即失效。 */
    @PostMapping("/api/identity/accounts/{accountId}/activation")
    public ResponseEntity<?> reissue(@PathVariable String accountId,
                                     @RequestParam(required = false) String tenantId) {
        try {
            String tenant = tenantId != null && !tenantId.isBlank() ? tenantId
                    : com.shoppilot.bizmock.tenant.TenantContextHolder.tenantId();
            ActivationTicket ticket = activation.reissueActivation(tenant, accountId);
            return ResponseEntity.ok(Map.of("username", ticket.username(), "expiresAt", ticket.expiresAt(),
                    "code", ticket.code()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", invalid.getMessage()));
        }
    }

    @PostMapping("/api/identity/activate")
    public ResponseEntity<?> activate(@RequestBody AccountActivationRequest request) {
        try {
            return ResponseEntity.ok(activation.activate(request));
        } catch (AccountActivationService.ActivationExpired expired) {
            return ResponseEntity.status(HttpStatus.GONE).body(Map.of("message", expired.getMessage()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("message", invalid.getMessage()));
        }
    }
}

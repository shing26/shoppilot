package com.shoppilot.gateway.web;

import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.store.StoreProfileProperties;
import com.shoppilot.gateway.store.StoreProfileService;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 当前店铺的只读资料（round37）。
 *
 * <p>租户只从已验签身份取，不接受请求参数；未登记租户返回 404，前端据此只显示店铺码，
 * 不编造店名。买家端与坐席端共用这一个读面。
 */
@RestController
@RequestMapping("/api/v1/support")
public class StoreProfileController {

    private final StoreProfileService storeProfiles;
    private final com.shoppilot.gateway.tenant.TenantCatalogClient catalog;

    public StoreProfileController(StoreProfileService storeProfiles,
                                  com.shoppilot.gateway.tenant.TenantCatalogClient catalog) {
        this.storeProfiles = storeProfiles;
        this.catalog = catalog;
    }


    @GetMapping("/store-profile")
    public ResponseEntity<Map<String, Object>> profile() {
        String tenantId = TenantContext.tenantId();
        // D2-A：DB（biz-mock 目录）有记录且 ACTIVE 时 DB 胜出；不可达 502 fail-closed。
        try {
            Optional<com.shoppilot.tool.tenant.TenantView> fromDb = catalog.active(tenantId);
            if (fromDb.isPresent()) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("tenantId", tenantId);
                body.put("name", fromDb.get().name());
                body.put("business", fromDb.get().business());
                body.put("guarantees", fromDb.get().guarantees());
                return ResponseEntity.ok(body);
            }
            // DB 里该租户存在但不是 ACTIVE（DRAFT/DISABLED）→ 404，不回退静态副本。
            if (catalog.any(tenantId).isPresent()) {
                return ResponseEntity.notFound().build();
            }
        } catch (com.shoppilot.gateway.tenant.TenantCatalogClient.Unavailable unavailable) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY.value())
                    .body(Map.of("code", ApiError.DOWNSTREAM_UNREACHABLE, "message", "店铺目录不可达"));
        }
        // DB 无该租户 → T001–T004 静态副本兼容回退（既有行为不变）。
        Optional<StoreProfileProperties.Profile> found = storeProfiles.find(tenantId);
        if (found.isEmpty()) {
            return ResponseEntity.notFound().build();
        }
        StoreProfileProperties.Profile profile = found.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tenantId", tenantId);
        body.put("name", profile.name());
        body.put("business", profile.business());
        body.put("guarantees", profile.guarantees());
        return ResponseEntity.ok(body);
    }
}

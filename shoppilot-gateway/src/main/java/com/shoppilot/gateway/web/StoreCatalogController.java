package com.shoppilot.gateway.web;

import com.shoppilot.gateway.tenant.TenantCatalogClient;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 公共店铺目录（B15-SP / D2）：匿名可读，只返回 ACTIVE 的 {tenantId,name,domain}。
 *
 * <p>biz-mock 不可达时 502 fail-closed（首页显示错误态，不显示硬编码卡）。
 */
@RestController
@RequestMapping("/api/v1/support")
public class StoreCatalogController {

    private final TenantCatalogClient catalog;
    private final ApiErrorWriter errors;

    public StoreCatalogController(TenantCatalogClient catalog, ApiErrorWriter errors) {
        this.catalog = catalog;
        this.errors = errors;
    }

    @GetMapping("/store-catalog")
    public ResponseEntity<?> catalog() {
        try {
            return ResponseEntity.ok(catalog.catalog());
        } catch (TenantCatalogClient.Unavailable unavailable) {
            return errors.entity(HttpStatus.BAD_GATEWAY.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    unavailable.getMessage());
        }
    }
}

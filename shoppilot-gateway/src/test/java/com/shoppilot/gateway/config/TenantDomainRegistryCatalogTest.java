package com.shoppilot.gateway.config;

import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.tenant.TenantView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B15-SP / ADR 0093 / AC8：DB（目录）有该租户 → DB 的 domain 胜出（唯一写源）；
 * DB 无记录 → T001–T004 静态 yml 回退；目录不可达 → 保留静态回退（域解析不是授权判断）。
 * 既有构造器（不注入 catalog）行为不变，由 TenantDomainRegistryTest 钉住。
 */
class TenantDomainRegistryCatalogTest {

    private TenantDomainRegistry registry() {
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.tenantDomains()).thenReturn(new GatewayProperties.TenantDomains(
                Map.of("T001", "ECOMMERCE", "T004", "HOTEL")));
        return new TenantDomainRegistry(properties);
    }

    @Test
    @DisplayName("DB domain 胜出：静态写 ECOMMERCE 的 T001 在 DB 是 HOTEL → HOTEL")
    void dbDomainWinsOverStatic() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenReturn(Optional.of(
                new TenantView("T001", "店", "HOTEL", "ACTIVE", 50, "主营", "保障")));
        TenantDomainRegistry registry = registry();
        registry.setCatalog(catalog);

        assertThat(registry.resolve("T001")).isEqualTo(Domain.HOTEL);
    }

    @Test
    @DisplayName("DB 有记录但无该租户（目录可达）→ UNKNOWN，不回退静态副本（DB 是唯一写源）")
    void dbReachableButTenantAbsentIsUnknown() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenReturn(Optional.empty());
        TenantDomainRegistry registry = registry();
        registry.setCatalog(catalog);

        assertThat(registry.resolve("T001")).isEqualTo(Domain.UNKNOWN);
        assertThat(registry.resolve("T004")).isEqualTo(Domain.UNKNOWN);
    }

    @Test
    @DisplayName("目录不可达 → 保留静态回退，不抛出")
    void unavailableFallsBackToStatic() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        TenantDomainRegistry registry = registry();
        registry.setCatalog(catalog);

        assertThat(registry.resolve("T001")).isEqualTo(Domain.ECOMMERCE);
    }
}

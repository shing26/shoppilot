package com.shoppilot.gateway.store;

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
 * B15-SP / ADR 0093 / AC8：DB（目录）有该租户 → 店名/主营取 DB 值；
 * DB 无记录 → T001–T004 静态副本兼容回退；目录不可达 → 保留静态回退（提示词不是授权判断）。
 * 既有构造器（不注入 catalog）行为不变，由 StoreProfileServiceTest 钉住。
 */
class StoreProfileServiceCatalogTest {

    private StoreProfileService service() {
        return new StoreProfileService(new StoreProfileProperties(Map.of(
                "T001", new StoreProfileProperties.Profile("静态店名", "静态主营", "静态保障"))));
    }

    @Test
    @DisplayName("DB 有该租户：DB 店名/主营胜出，不取静态副本")
    void dbWinsOverStatic() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenReturn(Optional.of(
                new TenantView("T001", "DB 店名", "ECOMMERCE", "ACTIVE", 50, "DB 主营", "DB 保障")));
        StoreProfileService service = service();
        service.setCatalog(catalog);

        StoreProfileProperties.Profile found = service.find("T001").orElseThrow();

        assertThat(found.name()).isEqualTo("DB 店名");
        assertThat(found.business()).isEqualTo("DB 主营");
        assertThat(found.guarantees()).isEqualTo("DB 保障");
    }

    @Test
    @DisplayName("目录可达但无该租户 → 空，不回退静态副本（DB 是唯一写源）")
    void dbReachableButTenantAbsentIsEmpty() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenReturn(Optional.empty());
        StoreProfileService service = service();
        service.setCatalog(catalog);

        assertThat(service.find("T001")).isEmpty();
    }

    @Test
    @DisplayName("未注入目录客户端（既有构造器）→ 静态副本仍生效，既有行为不变")
    void legacyConstructorUsesStatic() {
        assertThat(service().find("T001").orElseThrow().name()).isEqualTo("静态店名");
    }

    @Test
    @DisplayName("DB 里未知租户且静态无副本 → 空（不借别家店资料）")
    void unknownTenantEmpty() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T999")).thenReturn(Optional.empty());
        StoreProfileService service = service();
        service.setCatalog(catalog);

        assertThat(service.find("T999")).isEmpty();
    }

    @Test
    @DisplayName("目录不可达（Unavailable）→ 保留静态回退，不抛出")
    void unavailableFallsBackToStatic() {
        TenantCatalogClient catalog = mock(TenantCatalogClient.class);
        when(catalog.any("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        StoreProfileService service = service();
        service.setCatalog(catalog);

        assertThat(service.find("T001").orElseThrow().name()).isEqualTo("静态店名");
    }
}

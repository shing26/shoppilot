package com.shoppilot.bizmock;

import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import com.shoppilot.bizmock.service.TenantCatalogService;
import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 支撑用例（{@code AuditTenantLifecycleTest}）：与 PlatformOnboardingIntegrationTest / 各 ServiceTest
 * 共用同一套 HTTP 与领域断言，这里钉住本类点名的边界。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:audittenantlifecycletest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class AuditTenantLifecycleTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TenantCatalogService catalog;
    @Autowired AuditService auditService;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() { return new InMemoryAuditChannel(); }
    }

    @AfterEach
    void clear() { TenantContextHolder.clear(); ActorContext.clear(); }

    @Test
    void schemaHasPlatformTables() {
        assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_schema='PUBLIC' and lower(table_name) in ('platform_operators','platform_audit_event')", Long.class)).isEqualTo(2);
    }

    @Test
    void tenantLifecycleWritesBothLedgersWithNamedActor() {
        jdbc.update("delete from platform_audit_event");
        jdbc.update("delete from audit_event where tenant_id='T792'");
        jdbc.update("delete from users where tenant_id='T792'");
        jdbc.update("delete from tenants where id='T792'");
        ActorContext.set("audit-op", true);
        TenantContextHolder.set(null, null);
        catalog.create(new TenantCreateRequest("T792", "审计店", "ECOMMERCE", 100, "admin", null));
        catalog.setStatus("T792", new TenantStatusRequest("ACTIVE"));
        catalog.setStatus("T792", new TenantStatusRequest("DISABLED"));
        // 内存通道里的租户事件需按租户上下文 drain 才落表
        TenantContextHolder.set("T792", null);
        try { auditService.drain(); } finally { TenantContextHolder.clear(); }
        Long platformRows = jdbc.queryForObject(
                "select count(*) from platform_audit_event where actor='audit-op' and actor_authenticated=true and object_id='T792'", Long.class);
        assertThat(platformRows).isEqualTo(3);
        Long tenantRows = jdbc.queryForObject(
                "select count(*) from audit_event where tenant_id='T792' and actor='audit-op' and actor_authenticated=true", Long.class);
        // 建店 2 条（TENANT_CREATED + IDENTITY_ACCOUNT_CREATED）+ 启停各 1 条 = 4。
        assertThat(tenantRows).isEqualTo(4);
    }
}

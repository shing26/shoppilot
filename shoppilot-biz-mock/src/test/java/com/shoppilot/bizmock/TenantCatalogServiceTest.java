package com.shoppilot.bizmock;

import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.service.TenantCatalogService;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B15-SP / D2：建店事务、单写源、状态门控、零静态写入。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:tenant-catalog;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class TenantCatalogServiceTest {

    @Autowired TenantCatalogService catalog;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() { return new InMemoryAuditChannel(); }
    }

    @org.junit.jupiter.api.BeforeEach
    void reset() {
        jdbc.update("delete from platform_audit_event");
        jdbc.update("delete from audit_event where tenant_id like 'T7%'");
        jdbc.update("delete from users where tenant_id like 'T7%'");
        jdbc.update("delete from tenants where id like 'T7%'");
    }

    @AfterEach
    void clear() {
        TenantContextHolder.clear();
        ActorContext.clear();
    }

    private void asOperator() {
        TenantContextHolder.set(null, null);
        ActorContext.set("ops-admin", true);
    }

    @Test
    void createMakesDraftWithAdminAndOneTimeCode() {
        asOperator();
        var view = catalog.create(new TenantCreateRequest("T777", "测试店", "ECOMMERCE", 200, "admin", null));
        assertThat(view.status()).isEqualTo("DRAFT");
        assertThat(view.activation()).isNotNull();
        String plain = view.activation().code();
        String hash = jdbc.queryForObject("select activation_token_hash from users where username='admin' and tenant_id='T777'", String.class);
        assertThat(hash).isNotEqualTo(plain);
        assertThat(jdbc.queryForObject("select pending_activation from users where username='admin' and tenant_id='T777'", Boolean.class)).isTrue();
    }

    @Test
    void duplicateTenantIsRejected() {
        asOperator();
        catalog.create(new TenantCreateRequest("T778", "测试店", "ECOMMERCE", 200, "admin", null));
        assertThatThrownBy(() -> catalog.create(new TenantCreateRequest("T778", "测试店", "ECOMMERCE", 200, "admin2", null)))
                .isInstanceOf(TenantCatalogService.TenantExists.class);
    }

    @Test
    void invalidInputsRejected() {
        assertThatThrownBy(() -> catalog.create(new TenantCreateRequest("bad", "店", "ECOMMERCE", 200, "admin", null)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> catalog.create(new TenantCreateRequest("T779", "店", "UNKNOWN", 200, "admin", null)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void catalogOnlyShowsActive() {
        asOperator();
        catalog.create(new TenantCreateRequest("T780", "草稿店", "ECOMMERCE", 200, "admin", null));
        assertThat(catalog.catalog()).noneMatch(e -> e.tenantId().equals("T780"));
        catalog.setStatus("T780", new TenantStatusRequest("ACTIVE"));
        assertThat(catalog.catalog()).anyMatch(e -> e.tenantId().equals("T780"));
        catalog.setStatus("T780", new TenantStatusRequest("DISABLED"));
        assertThat(catalog.catalog()).noneMatch(e -> e.tenantId().equals("T780"));
    }

    @Test
    void seededTenantsAreActiveAndT004IsHotel() {
        assertThat(jdbc.queryForObject("select status from tenants where id='T001'", String.class)).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("select domain from tenants where id='T004'", String.class)).isEqualTo("HOTEL");
    }
}

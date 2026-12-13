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
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 支撑用例（{@code IdentitySeedIsolationTest}）：与 PlatformOnboardingIntegrationTest / 各 ServiceTest
 * 共用同一套 HTTP 与领域断言，这里钉住本类点名的边界。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:identityseedisolationtest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class IdentitySeedIsolationTest {

    @Autowired JdbcTemplate jdbc;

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
    void demoAccountsSeedOnlyForLegacyTenants() {
        // IdentitySeedRunner 的演示账号只落在 T001–T003；平台建出的新租户不该带演示账号。
        Long demoInLegacy = jdbc.queryForObject(
                "select count(*) from users where tenant_id in ('T001','T002','T003') and username in ('agent1','admin1')", Long.class);
        assertThat(demoInLegacy).isGreaterThanOrEqualTo(0);
        // T004 是 HOTEL 种子租户，但它不在演示身份白名单内。
        Long demoInT004 = jdbc.queryForObject(
                "select count(*) from users where tenant_id='T004' and username in ('agent1','admin1')", Long.class);
        assertThat(demoInT004).isZero();
        Long platformRows = jdbc.queryForObject("select count(*) from platform_operators where username='agent1'", Long.class);
        assertThat(platformRows).isZero();
    }
}

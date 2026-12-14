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
import com.shoppilot.bizmock.service.AccountActivationService;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.StaffAccountCreateRequest;
import com.shoppilot.tool.identity.StaffAccountView;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 支撑用例（{@code IdentityAccountAdminTest}）：与 PlatformOnboardingIntegrationTest / 各 ServiceTest
 * 共用同一套 HTTP 与领域断言，这里钉住本类点名的边界。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:identityaccountadmintest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class IdentityAccountAdminTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TenantCatalogService catalog;
    @Autowired AccountActivationService activation;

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
    void adminCanListStaffAndCreateAgent() {
        jdbc.update("delete from users where tenant_id='T791'");
        jdbc.update("delete from tenants where id='T791'");
        ActorContext.set("ops-admin", true);
        TenantContextHolder.set(null, null);
        catalog.create(new TenantCreateRequest("T791", "员工店", "ECOMMERCE", 100, "admin", null));
        TenantContextHolder.set("T791", null);
        // AC6：createAgent 回执必须带一次性邀请码与过期时间（库里仍只存哈希）。
        var created = activation.createAgent(new StaffAccountCreateRequest("agent-791", "坐席甲"));
        assertThat(created.account().role().name()).isEqualTo("AGENT");
        assertThat(created.account().pendingActivation()).isTrue();
        assertThat(created.ticket().code()).isNotBlank();
        assertThat(created.ticket().expiresAt()).isAfter(Instant.now());
        // 该码能直接激活（不依赖重发绕行）。
        var activated = activation.activate(new AccountActivationRequest("T791", "agent-791",
                created.ticket().code(), "agent-pass-791"));
        assertThat(activated.pendingActivation()).isFalse();
        assertThat(activated.active()).isTrue();
        var staff = activation.listStaff();
        assertThat(staff).extracting(StaffAccountView::username).contains("admin", "agent-791");
        assertThat(staff).allSatisfy(a -> assertThat(a.role().name()).isIn("ADMIN", "AGENT"));
    }
}

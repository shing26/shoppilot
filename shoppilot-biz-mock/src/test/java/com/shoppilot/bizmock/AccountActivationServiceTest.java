package com.shoppilot.bizmock;

import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.service.AccountActivationService;
import com.shoppilot.bizmock.service.TenantCatalogService;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantCreateRequest;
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

/** B15-SP / D3：一次性邀请码、弱口令 400、单次使用、重发作废。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:activation;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class AccountActivationServiceTest {

    @Autowired TenantCatalogService catalog;
    @Autowired AccountActivationService activation;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() { return new InMemoryAuditChannel(); }
    }

    @org.junit.jupiter.api.BeforeEach
    void reset() {
        jdbc.update("delete from audit_event where tenant_id='T788'");
        jdbc.update("delete from users where tenant_id='T788'");
        jdbc.update("delete from tenants where id='T788'");
    }

    @AfterEach
    void clear() { TenantContextHolder.clear(); ActorContext.clear(); }

    private String createStore() {
        TenantContextHolder.set(null, null);
        ActorContext.set("ops-admin", true);
        var view = catalog.create(new TenantCreateRequest("T788", "激活店", "ECOMMERCE", 200, "admin", null));
        return view.activation().code();
    }

    @Test
    void weakPasswordDoesNotConsumeCode() {
        String code = createStore();
        assertThatThrownBy(() -> activation.activate(new AccountActivationRequest("T788", "admin", code, "short")))
                .isInstanceOf(IllegalArgumentException.class);
        // 码仍可用
        var view = activation.activate(new AccountActivationRequest("T788", "admin", code, "strong-pass-1"));
        assertThat(view.role()).isEqualTo(UserRole.ADMIN);
        assertThat(jdbc.queryForObject("select pending_activation from users where tenant_id='T788' and username='admin'", Boolean.class)).isFalse();
    }

    @Test
    void codeIsSingleUse() {
        String code = createStore();
        activation.activate(new AccountActivationRequest("T788", "admin", code, "strong-pass-1"));
        assertThatThrownBy(() -> activation.activate(new AccountActivationRequest("T788", "admin", code, "strong-pass-1")))
                .satisfiesAnyOf(
                        e -> assertThat(e).isInstanceOf(AccountActivationService.ActivationExpired.class),
                        e -> assertThat(e).isInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void reissueInvalidatesOldCode() {
        String oldCode = createStore();
        String accountId = jdbc.queryForObject("select id from users where tenant_id='T788' and username='admin'", String.class);
        var ticket = activation.reissueActivation("T788", accountId);
        assertThat(ticket.code()).isNotEqualTo(oldCode);
        assertThatThrownBy(() -> activation.activate(new AccountActivationRequest("T788", "admin", oldCode, "strong-pass-1")))
                .isInstanceOf(IllegalArgumentException.class);
        activation.activate(new AccountActivationRequest("T788", "admin", ticket.code(), "strong-pass-1"));
    }

    @Test
    void passwordEqualToTenantOrUsernameRejected() {
        String code = createStore();
        assertThatThrownBy(() -> activation.activate(new AccountActivationRequest("T788", "admin", code, "T788")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> activation.activate(new AccountActivationRequest("T788", "admin", code, "admin")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

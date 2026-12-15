package com.shoppilot.bizmock;

import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.bizmock.web.PlatformAuthController;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import com.shoppilot.bizmock.service.PlatformAuditService;
import com.shoppilot.bizmock.service.PlatformOperatorService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 支撑用例（{@code PlatformAuthControllerTest}）：与 PlatformOnboardingIntegrationTest / 各 ServiceTest
 * 共用同一套 HTTP 与领域断言，这里钉住本类点名的边界。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:platformauthcontrollertest;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class PlatformAuthControllerTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformOperatorService operators;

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
    void bootstrapIsOneShotAndLoginIssuesNamedOperator() {
        jdbc.update("delete from platform_audit_event");
        jdbc.update("delete from platform_operators");
        var op = operators.bootstrap("ctrl-op", "ctrl-pass-1", "控制页运营");
        assertThat(op.username()).isEqualTo("ctrl-op");
        assertThatThrownBy(() -> operators.bootstrap("ctrl-op-2", "ctrl-pass-2", "另一个"))
                .isInstanceOf(PlatformOperatorService.AlreadyBootstrapped.class);
        var logged = operators.authenticate("ctrl-op", "ctrl-pass-1");
        assertThat(logged.id()).isEqualTo(op.id());
        assertThatThrownBy(() -> operators.authenticate("ctrl-op", "wrong-pass"))
                .isInstanceOf(PlatformOperatorService.BadCredentials.class);
    }

    @Test
    void auditForwardsObjectIdToService() {
        PlatformAuditService service = mock(PlatformAuditService.class);
        when(service.recent(null, null, "T901", 50)).thenReturn(List.of());
        PlatformAuthController controller = new PlatformAuthController(mock(PlatformOperatorService.class), service);

        var response = controller.audit(null, null, "T901", 50);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(service).recent(null, null, "T901", 50);
    }
}

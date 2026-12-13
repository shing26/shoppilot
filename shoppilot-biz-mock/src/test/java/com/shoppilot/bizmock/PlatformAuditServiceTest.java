package com.shoppilot.bizmock;

import com.shoppilot.bizmock.repo.PlatformAuditEventRowRepository;
import com.shoppilot.bizmock.service.PlatformAuditService;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B15-SP：平台账本具名 actor + authenticated=true，无 token/邀请码。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:platform-audit;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1"
})
class PlatformAuditServiceTest {

    @Autowired PlatformAuditService audit;
    @Autowired PlatformAuditEventRowRepository rows;
    @Autowired JdbcTemplate jdbc;

    @Test
    void namedAuthenticatedActorIsPersisted() {
        audit.publish(AuditActions.PLATFORM_TENANT_CREATED, "TENANT", "T005",
                Actor.authenticated("ops-admin"), "domain=ECOMMERCE status=DRAFT");
        var row = rows.findByActionOrderByOccurredAtDesc(AuditActions.PLATFORM_TENANT_CREATED,
                org.springframework.data.domain.PageRequest.of(0, 1)).get(0);
        assertThat(row.getActor()).isEqualTo("ops-admin");
        assertThat(row.isActorAuthenticated()).isTrue();
        // 平台账本没有 tenant_id 列
        assertThat(jdbc.queryForObject("select count(*) from information_schema.columns where table_name='PLATFORM_AUDIT_EVENT' and column_name='TENANT_ID'", Long.class)).isZero();
    }

    @Test
    void unauthenticatedActorIsRejected() {
        assertThatThrownBy(() -> audit.publish(AuditActions.PLATFORM_TENANT_CREATED, "TENANT", "T005",
                Actor.SYSTEM, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noSecretsInDetail() {
        audit.publish(AuditActions.PLATFORM_TENANT_CREATED, "TENANT", "T005",
                Actor.authenticated("ops-admin"), "domain=ECOMMERCE status=DRAFT");
        String details = jdbc.queryForObject("select coalesce(string_agg(detail,' '),'') from platform_audit_event", String.class);
        assertThat(details).doesNotContain("password", "token", "code", "secret");
    }
}

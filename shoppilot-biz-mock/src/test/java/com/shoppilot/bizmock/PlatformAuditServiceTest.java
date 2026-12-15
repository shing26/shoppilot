package com.shoppilot.bizmock;

import com.shoppilot.bizmock.domain.PlatformAuditEventRow;
import com.shoppilot.bizmock.repo.PlatformAuditEventRowRepository;
import com.shoppilot.bizmock.service.PlatformAuditService;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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

    @Test
    void searchCombinesActionOperatorAndObjectIdWithAnd() {
        String action = "PLATFORM_OPERATOR_STATUS_CHANGED";
        audit.publish(action, "OPERATOR", "OP-FILTER-1", Actor.authenticated("ops-filter-a"), "active=false");
        audit.publish(action, "OPERATOR", "OP-FILTER-1", Actor.authenticated("ops-filter-b"), "active=false");
        audit.publish(action, "OPERATOR", "OP-FILTER-2", Actor.authenticated("ops-filter-a"), "active=false");
        audit.publish("PLATFORM_OPERATOR_PASSWORD_CHANGED", "OPERATOR", "OP-FILTER-1",
                Actor.authenticated("ops-filter-a"), "version=2");

        var combined = audit.recent(action, "ops-filter-a", "OP-FILTER-1", 50);
        assertThat(combined).hasSize(1);
        assertThat(combined.get(0).actor()).isEqualTo("ops-filter-a");
        assertThat(combined.get(0).objectId()).isEqualTo("OP-FILTER-1");
        assertThat(combined.get(0).action()).isEqualTo(action);

        // 空值忽略：action 空白仍按 operator + objectId 过滤
        assertThat(audit.recent("  ", "ops-filter-a", "OP-FILTER-2", 50)).hasSize(1);
        // 只有 objectId：返回该对象的全部动作
        assertThat(audit.recent(null, null, "OP-FILTER-1", 50)).hasSize(3);
        // 只有 action：不再二选一，返回该动作的全部具名操作人
        assertThat(audit.recent(action, null, null, 50)).hasSize(3);
        // 三参重载等价于 objectId 为空
        assertThat(audit.recent(action, "ops-filter-b", 50)).hasSize(1);
    }

    @Test
    void searchOrdersByOccurredAtDesc() {
        String objectId = "OP-ORDER-1";
        Instant older = Instant.parse("2026-12-15T00:00:00Z");
        Instant newer = Instant.parse("2026-12-15T00:01:00Z");
        rows.save(new PlatformAuditEventRow("EV-ORDER-OLD", 1, "PLATFORM_OPERATOR_STATUS_CHANGED",
                "OPERATOR", objectId, "ops-order", true, "older", older));
        rows.save(new PlatformAuditEventRow("EV-ORDER-NEW", 1, "PLATFORM_OPERATOR_STATUS_CHANGED",
                "OPERATOR", objectId, "ops-order", true, "newer", newer));

        var found = audit.recent(null, null, objectId, 50);
        assertThat(found).extracting("eventId").containsExactly("EV-ORDER-NEW", "EV-ORDER-OLD");
    }

    @Test
    void searchClampsLimitToOneThroughTwoHundred() {
        PlatformAuditEventRowRepository mocked = mock(PlatformAuditEventRowRepository.class);
        when(mocked.search(any(), any(), any(), any())).thenReturn(List.of());
        PlatformAuditService service = new PlatformAuditService(mocked);

        service.recent(null, null, "OP-LIMIT", 0);
        service.recent(null, null, "OP-LIMIT", 500);

        ArgumentCaptor<Pageable> pages = ArgumentCaptor.forClass(Pageable.class);
        verify(mocked, org.mockito.Mockito.times(2)).search(any(), any(), any(), pages.capture());
        assertThat(pages.getAllValues()).extracting(Pageable::getPageSize).containsExactly(1, 200);
        assertThat(pages.getAllValues()).allMatch(page -> page.getPageNumber() == 0);
    }
}

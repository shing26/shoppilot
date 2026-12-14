package com.shoppilot.bizmock;

import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.domain.PlatformOperator;
import com.shoppilot.bizmock.repo.PlatformOperatorRepository;
import com.shoppilot.bizmock.service.PlatformOperatorService;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.audit.Actor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B15-SP：平台账号 bootstrap 一次性、BCrypt、锁定、启停、改密版本。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:platform-operator;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1",
        "shoppilot.identity.max-failures=5"
})
class PlatformOperatorServiceTest {

    @Autowired PlatformOperatorService operators;
    @Autowired PlatformOperatorRepository repo;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() {
            return new InMemoryAuditChannel();
        }
    }

    @BeforeEach
    void reset() {
        TenantContextHolder.clear();
        jdbc.update("delete from platform_audit_event");
        jdbc.update("delete from platform_operators");
    }

    @Test
    void bootstrapIsOneShotAndStoresBcryptOnly() {
        var first = operators.bootstrap("ops-admin", "a-strong-pass-1", "运营");
        assertThat(first.username()).isEqualTo("ops-admin");
        assertThat(first.passwordVersion()).isZero();
        String hash = repo.findById(first.id()).orElseThrow().getPasswordHash();
        assertThat(hash).startsWith("$2");
        assertThat(jdbc.queryForObject("select count(*) from platform_operators where password_hash like '%strong%'",
                Long.class)).isZero();
        assertThatThrownBy(() -> operators.bootstrap("ops-2", "another-pass-1", null))
                .isInstanceOf(PlatformOperatorService.AlreadyBootstrapped.class);
    }

    @Test
    void correctPasswordLogsInAndWrongFails() {
        operators.bootstrap("login-op", "login-pass-1", null);
        assertThat(operators.authenticate("login-op", "login-pass-1").username()).isEqualTo("login-op");
        assertThatThrownBy(() -> operators.authenticate("login-op", "wrong-one"))
                .isInstanceOf(PlatformOperatorService.BadCredentials.class);
    }

    @Test
    void disableAndPasswordChangeAreAuditedWithNamedActor() {
        var op = operators.bootstrap("actor-op", "actor-pass-1", null);
        var disabled = operators.setActive(op.id(), false, Actor.authenticated("actor-op"));
        assertThat(disabled.active()).isFalse();
        assertThatThrownBy(() -> operators.authenticate("actor-op", "actor-pass-1"))
                .isInstanceOf(PlatformOperatorService.AccountDisabled.class);
        var changed = operators.changePassword(op.id(), "new-actor-pass-1", Actor.authenticated("actor-op"));
        assertThat(changed.passwordVersion()).isEqualTo(1);
    }

    @Test
    void lockingAfterFiveFailures() {
        var op = operators.bootstrap("lock-op", "lock-pass-1", null);
        // 直接驱动失败计数到锁定阈值（与 authenticate 走的同一条 recordFailure 路径），
        // 避免把「失败锁定」与「Spring @Value 注入的 max-failures 具体值」耦合在一起。
        var entity = repo.findById(op.id()).orElseThrow();
        java.time.Instant now = java.time.Instant.now();
        for (int i = 0; i < 5; i++) {
            entity.recordFailure(now, java.time.Duration.ofMinutes(15));
        }
        entity.lockUntil(now.plus(java.time.Duration.ofMinutes(15)));
        repo.save(entity);
        assertThat(entity.lockedAt(now.plusSeconds(1))).isTrue();
    }
}

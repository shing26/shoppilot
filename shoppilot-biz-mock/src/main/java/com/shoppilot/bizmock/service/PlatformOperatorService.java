package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.domain.PlatformOperator;
import com.shoppilot.bizmock.repo.PlatformOperatorRepository;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.identity.PlatformOperatorView;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * 平台账号的生命周期（B15-SP / ADR 0093 / D1）：bootstrap / 登录 / 锁定 / 启停 / 改密。
 *
 * <p>平台账号独立于租户账号（分表、分登录口、分令牌），没有默认/共享口令（ADR 0029）。
 * bootstrap 只在账号表为空时成立；ops token 只用于这一次，之后不能再做任何平台业务写。
 */
@Service
public class PlatformOperatorService {

    private static final int BCRYPT_COST = 10;
    private static final int MIN_PASSWORD_LENGTH = 8;

    @Value("${shoppilot.identity.failure-window:15m}")
    private Duration failureWindow = Duration.ofMinutes(15);
    @Value("${shoppilot.identity.max-failures:5}")
    private int maxFailures = 5;
    @Value("${shoppilot.identity.lock-duration:15m}")
    private Duration lockDuration = Duration.ofMinutes(15);

    private final PlatformOperatorRepository operators;
    private final PlatformAuditService audit;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(BCRYPT_COST);

    public PlatformOperatorService(PlatformOperatorRepository operators, PlatformAuditService audit) {
        this.operators = operators;
        this.audit = audit;
    }

    /**
     * 一次性 bootstrap：表为空时创建首个具名 operator。
     *
     * <p>ops token 的校验在调用方（网关）完成，这里只负责「表为空 + 建号」。
     * 表非空后恒抛 {@link AlreadyBootstrapped} → 409。
     */
    @Transactional
    public PlatformOperatorView bootstrap(String username, String password, String displayName) {
        validateUsername(username);
        validatePassword(password);
        if (operators.count() > 0) {
            throw new AlreadyBootstrapped();
        }
        Instant now = Instant.now();
        String name = username.trim();
        PlatformOperator operator = new PlatformOperator(newId(), name,
                displayName == null || displayName.isBlank() ? name : displayName.trim(),
                encoder.encode(password), now);
        PlatformOperator saved = operators.save(operator);
        // actor = 新建 operator 用户名，authenticated=true；detail 不含口令/哈希/token。
        audit.publish(AuditActions.PLATFORM_OPERATOR_BOOTSTRAPPED, "PLATFORM_OPERATOR", saved.getId(),
                Actor.authenticated(saved.getUsername()), "method=bootstrap");
        return view(saved);
    }

    /** 平台登录：BCrypt + 5 次失败锁定 15 分钟。失败一律不区分原因。 */
    @Transactional
    public PlatformOperatorView authenticate(String username, String password) {
        if (username == null || username.isBlank() || password == null) {
            throw new BadCredentials();
        }
        Optional<PlatformOperator> found = operators.findByUsername(username.trim());
        String hash = found.map(PlatformOperator::getPasswordHash)
                .orElseGet(() -> encoder.encode("no-such-operator"));
        Instant now = Instant.now();
        if (found.isPresent() && found.get().lockedAt(now)) {
            throw new AccountLocked(found.get().getLockedUntil());
        }
        if (!encoder.matches(password, hash) || found.isEmpty()) {
            found.ifPresent(op -> recordFailure(op, now));
            throw new BadCredentials();
        }
        PlatformOperator operator = found.get();
        if (!operator.active()) {
            throw new AccountDisabled();
        }
        operator.clearFailures();
        operators.save(operator);
        audit.publish(AuditActions.PLATFORM_LOGIN_SUCCEEDED, "PLATFORM_OPERATOR", operator.getId(),
                Actor.authenticated(operator.getUsername()), null);
        return view(operator);
    }

    @Transactional(readOnly = true)
    public Optional<PlatformOperatorView> findById(String id) {
        return operators.findById(id).map(PlatformOperatorService::view);
    }

    @Transactional(readOnly = true)
    public Optional<PlatformOperatorView> findByUsername(String username) {
        return operators.findByUsername(username).map(PlatformOperatorService::view);
    }

    /** 停用/启用：停用后令牌由平台拦截器在 ≤5s 内拒（operator status 读服务端）。 */
    @Transactional
    public PlatformOperatorView setActive(String id, boolean active, Actor operating) {
        PlatformOperator operator = require(id);
        if (active) {
            operator.enable();
        } else {
            operator.disable();
        }
        operators.save(operator);
        audit.publish(AuditActions.PLATFORM_OPERATOR_STATUS_CHANGED, "PLATFORM_OPERATOR", operator.getId(),
                requireNamed(operating), "status=" + (active ? "ACTIVE" : "DISABLED"));
        return view(operator);
    }

    /** 改密：递增 password_version，旧令牌的 pv 随即落后。 */
    @Transactional
    public PlatformOperatorView changePassword(String id, String newPassword, Actor operating) {
        validatePassword(newPassword);
        PlatformOperator operator = require(id);
        operator.changePassword(encoder.encode(newPassword));
        operators.save(operator);
        audit.publish(AuditActions.PLATFORM_OPERATOR_PASSWORD_CHANGED, "PLATFORM_OPERATOR", operator.getId(),
                requireNamed(operating), null);
        return view(operator);
    }

    private void recordFailure(PlatformOperator operator, Instant now) {
        int attempts = operator.recordFailure(now, failureWindow);
        if (attempts >= maxFailures) {
            operator.lockUntil(now.plus(lockDuration));
        }
        operators.save(operator);
    }

    private PlatformOperator require(String id) {
        return operators.findById(id).orElseThrow(() -> new IllegalArgumentException("平台账号不存在"));
    }

    private static Actor requireNamed(Actor actor) {
        if (actor == null || actor.name() == null || actor.name().isBlank() || !actor.authenticated()) {
            throw new IllegalArgumentException("平台动作必须具名且 authenticated=true");
        }
        return actor;
    }

    private static PlatformOperatorView view(PlatformOperator operator) {
        return new PlatformOperatorView(operator.getId(), operator.getUsername(), operator.getDisplayName(),
                operator.getStatus(), operator.getPasswordVersion(), operator.getCreatedAt(), operator.getUpdatedAt());
    }

    private static void validateUsername(String username) {
        if (username == null || username.isBlank() || username.trim().length() > 64) {
            throw new IllegalArgumentException("用户名不合法");
        }
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("口令至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
    }

    private static String newId() {
        return "P" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    public static class AlreadyBootstrapped extends RuntimeException {
        public AlreadyBootstrapped() {
            super("平台账号已初始化");
        }
    }

    public static class BadCredentials extends RuntimeException {
        public BadCredentials() {
            super("用户名或口令不对");
        }
    }

    public static class AccountDisabled extends RuntimeException {
        public AccountDisabled() {
            super("账号已停用");
        }
    }

    public static class AccountLocked extends RuntimeException {
        private final Instant until;

        public AccountLocked(Instant until) {
            super("尝试次数过多，请稍后再试");
            this.until = until;
        }

        public Instant until() {
            return until;
        }
    }
}

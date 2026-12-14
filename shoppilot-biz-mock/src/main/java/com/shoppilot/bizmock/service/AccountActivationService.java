package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.UserAccount;
import com.shoppilot.bizmock.repo.UserAccountRepository;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.ActivationTicket;
import com.shoppilot.tool.identity.StaffAccountCreateRequest;
import com.shoppilot.tool.identity.StaffAccountView;
import com.shoppilot.tool.identity.UserRole;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 一次性邀请码的签发与消费、员工列表与建坐席（B15-SP / D3）。
 *
 * <p>邀请码是服务端签发、逐账号随机、单次使用的设密凭证：32 字节 CSPRNG → Base64URL，
 * DB 只存 SHA-256，TTL 7 天（默认，可配）。它不是初始口令、不是共享口令、不走找回口令流程。
 *
 * <p>激活与重发走 {@link AccountActivationWriteService}：本类先把会话 tenant 绑到目标租户
 * 再进事务，否则 Hibernate 的 @TenantId 会话在事务开启时固定在 PLATFORM 上。
 */
@Service
public class AccountActivationService {

    private static final int BCRYPT_COST = 10;
    private static final int MIN_PASSWORD_LENGTH = 8;
    /** 静态弱口令拒绝表（只存形状，不含示例口令字面量泄漏到契约/日志）。 */
    private static final List<String> WEAK_PASSWORDS = List.of(
            "12345678", "87654321", "password", "qwertyui", "abc12345", "11111111");

    private final UserAccountRepository accounts;
    private final AuditService audit;
    private final AccountActivationWriteService writer;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(BCRYPT_COST);
    private final SecureRandom random = new SecureRandom();

    @Value("${shoppilot.identity.activation-ttl:7d}")
    private Duration activationTtl = Duration.ofDays(7);

    public AccountActivationService(UserAccountRepository accounts, AuditService audit,
                                    AccountActivationWriteService writer) {
        this.accounts = accounts;
        this.audit = audit;
        this.writer = writer;
    }

    /** 生成一枚明文邀请码；调用方只把它放进一次性响应，库里只存 {@link #hash}。 */
    public static String newCode() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 邀请码的 SHA-256 hex（只存哈希，库被读走也换不出可用码）。 */
    public static String hash(String plain) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JVM 缺少 SHA-256", impossible);
        }
    }

    /** 口令策略：长度、与用户名/租户号相等、静态弱口令拒绝表。抛 IllegalArgumentException 表示 400。 */
    public static void validatePassword(String password, String username, String tenantId) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("口令至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
        String lower = password.toLowerCase();
        if (username != null && lower.equals(username.toLowerCase())) {
            throw new IllegalArgumentException("口令不能与用户名相同");
        }
        if (tenantId != null && lower.equals(tenantId.toLowerCase())) {
            throw new IllegalArgumentException("口令不能与租户号相同");
        }
        if (WEAK_PASSWORDS.contains(lower)) {
            throw new IllegalArgumentException("口令过于简单");
        }
    }

    /** 用一次性邀请码设置口令并激活；弱口令 400 且码不消费。 */
    public StaffAccountView activate(AccountActivationRequest request) {
        String tenantId = request.tenantId();
        if (tenantId == null || tenantId.isBlank() || request.username() == null || request.code() == null) {
            throw new IllegalArgumentException("激活参数不完整");
        }
        return inTenant(tenantId, () -> writer.activate(request));
    }

    /** 员工列表：只读本租户的 AGENT/ADMIN，不含哈希/邀请码。 */
    @Transactional(readOnly = true)
    public List<StaffAccountView> listStaff() {
        String tenantId = TenantContextHolder.tenantId();
        return accounts.findAll().stream()
                .filter(a -> a.getRole() == UserRole.AGENT || a.getRole() == UserRole.ADMIN)
                .filter(a -> tenantId.equals(a.getTenantId()))
                .map(AccountActivationService::view)
                .toList();
    }

    /**
     * 建坐席回执：视图不含码/哈希，明文邀请码只在该次响应的 ticket 里出现一次（AC6）。
     */
    public record CreatedStaffAccount(StaffAccountView account, ActivationTicket ticket) {
    }

    /** 建坐席：租户 ADMIN 只能建 AGENT，返回账号视图 + 一次性邀请码（库里只存哈希）。 */
    @Transactional
    public CreatedStaffAccount createAgent(StaffAccountCreateRequest request) {
        String tenantId = TenantContextHolder.tenantId();
        String username = request.username();
        if (username == null || username.isBlank() || username.trim().length() > 64) {
            throw new IllegalArgumentException("用户名不合法");
        }
        if (accounts.findByUsername(username.trim()).isPresent()) {
            throw new IllegalStateException("用户名已被占用");
        }
        String code = newCode();
        Instant now = Instant.now();
        Instant expires = now.plus(activationTtl);
        String unusable = encoder.encode(newCode());
        UserAccount account = new UserAccount(newAccountId(), tenantId, username.trim(), unusable,
                UserRole.AGENT, null,
                request.displayName() == null || request.displayName().isBlank()
                        ? username.trim() : request.displayName().trim(), now);
        account.issueActivation(hash(code), expires, now);
        UserAccount saved = accounts.save(account);
        audit.publish(AuditActions.IDENTITY_ACCOUNT_CREATED, "USER", saved.getId(),
                Actor.authenticated(currentActor()), "role=AGENT method=activation_code");
        StaffAccountView view = new StaffAccountView(saved.getId(), saved.getTenantId(), saved.getUsername(),
                saved.getRole(), saved.getDisplayName(), saved.active(), saved.pendingActivation());
        return new CreatedStaffAccount(view, new ActivationTicket(saved.getUsername(), code, expires));
    }

    /** 重发邀请码：覆盖旧哈希，旧码立即失效。 */
    public ActivationTicket reissueActivation(String tenantId, String accountId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("激活参数不完整");
        }
        return inTenant(tenantId, () -> writer.reissueActivation(tenantId, accountId, activationTtl));
    }

    /** 平台建店事务调用：给首管理员挂上邀请码（不返回给本服务以外，明文由调用方一次性回）。 */
    public ActivationTicket issueForNewAccount(UserAccount account, Instant now) {
        String code = newCode();
        Instant expires = now.plus(activationTtl);
        account.issueActivation(hash(code), expires, now);
        return new ActivationTicket(account.getUsername(), code, expires);
    }

    private <T> T inTenant(String tenantId, java.util.function.Supplier<T> work) {
        String previous = TenantContextHolder.tenantIdOrNull();
        try {
            TenantContextHolder.set(tenantId, null);
            return work.get();
        } finally {
            TenantContextHolder.set(previous, null);
        }
    }

    private static StaffAccountView view(UserAccount account) {
        return new StaffAccountView(account.getId(), account.getTenantId(), account.getUsername(),
                account.getRole(), account.getDisplayName(), account.active(), account.pendingActivation());
    }

    private static String currentActor() {
        return ActorContext.actor().name();
    }

    private static String newAccountId() {
        return "U" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    /** 邀请码已用或过期（激活返回 410，区别于码错的 400）。 */
    public static class ActivationExpired extends RuntimeException {
        public ActivationExpired() {
            super("邀请码已失效");
        }
    }
}

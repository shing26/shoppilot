package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.UserAccount;
import com.shoppilot.bizmock.repo.UserAccountRepository;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.identity.AccountActivationRequest;
import com.shoppilot.tool.identity.ActivationTicket;
import com.shoppilot.tool.identity.StaffAccountView;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * B15-SP：激活/重发的实际落笔点。单独成 bean 让调用方在事务开启前绑好 session tenant
 * （见 {@link TenantWriteService} 的同类说明）。
 */
@Service
public class AccountActivationWriteService {

    private final UserAccountRepository accounts;
    private final AuditService audit;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);

    public AccountActivationWriteService(UserAccountRepository accounts, AuditService audit) {
        this.accounts = accounts;
        this.audit = audit;
    }

    @Transactional
    public StaffAccountView activate(AccountActivationRequest request) {
        String tenantId = request.tenantId();
        UserAccount account = accounts.findByUsername(request.username().trim())
                .orElseThrow(() -> new IllegalArgumentException("激活凭证无效"));
        Instant now = Instant.now();
        boolean expired = account.getActivationExpiresAt() != null
                && !account.getActivationExpiresAt().isAfter(now);
        boolean used = account.getActivationUsedAt() != null;
        if (expired || used) {
            throw new AccountActivationService.ActivationExpired();
        }
        AccountActivationService.validatePassword(request.newPassword(), account.getUsername(), tenantId);
        boolean ok = account.activate(AccountActivationService.hash(request.code()),
                encoder.encode(request.newPassword()), now);
        if (!ok) {
            throw new IllegalArgumentException("激活凭证无效");
        }
        accounts.save(account);
        audit.publish(AuditActions.IDENTITY_ACCOUNT_ACTIVATED, "USER", account.getId(),
                Actor.authenticated(account.getUsername()), "method=activation_code");
        return view(account);
    }

    @Transactional
    public ActivationTicket reissueActivation(String tenantId, String accountId, java.time.Duration ttl) {
        UserAccount account = accounts.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("账号不存在"));
        String code = AccountActivationService.newCode();
        Instant now = Instant.now();
        account.issueActivation(AccountActivationService.hash(code), now.plus(ttl), now);
        accounts.save(account);
        audit.publish(AuditActions.IDENTITY_ACCOUNT_ACTIVATION_REISSUED, "USER", account.getId(),
                Actor.authenticated(currentActor()), "method=activation_code");
        return new ActivationTicket(account.getUsername(), code, now.plus(ttl));
    }

    private static StaffAccountView view(UserAccount account) {
        return new StaffAccountView(account.getId(), account.getTenantId(), account.getUsername(),
                account.getRole(), account.getDisplayName(), account.active(), account.pendingActivation());
    }

    private static String currentActor() {
        return com.shoppilot.bizmock.tenant.ActorContext.actor().name();
    }
}

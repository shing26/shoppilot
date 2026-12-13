package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.Tenant;
import com.shoppilot.bizmock.domain.UserAccount;
import com.shoppilot.bizmock.repo.TenantRepository;
import com.shoppilot.bizmock.repo.UserAccountRepository;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.identity.ActivationTicket;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import com.shoppilot.tool.tenant.TenantView;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * B15-SP：创建/改状态的实际落笔点。
 *
 * <p>单独成 bean 是为了让调用方在**事务开始之前**先用 {@code TenantContextHolder.set(targetTenant, null)}
 * 把会话 tenant 绑好——Hibernate 的 {@code CurrentTenantIdentifierResolver} 在事务开启时就固定了 session 的 tenant，
 * 在事务方法体内再改上下文已经来不及（会把 @TenantId 行写到 PLATFORM 会话上，触发
 * "assigned tenant id differs from current tenant id"）。把 {@code @Transactional} 放到这个 bean，
 * 调用方（{@link TenantCatalogService}）先设上下文再调进来，就规避了时序问题。
 */
@Service
public class TenantWriteService {

    private static final int BCRYPT_COST = 10;

    private final TenantRepository tenants;
    private final UserAccountRepository accounts;
    private final AccountActivationService activation;
    private final AuditService audit;
    private final PlatformAuditService platformAudit;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(BCRYPT_COST);

    public TenantWriteService(TenantRepository tenants, UserAccountRepository accounts,
                              AccountActivationService activation, AuditService audit,
                              PlatformAuditService platformAudit) {
        this.tenants = tenants;
        this.accounts = accounts;
        this.activation = activation;
        this.audit = audit;
        this.platformAudit = platformAudit;
    }

    @Transactional
    public TenantView create(TenantCreateRequest request) {
        Actor actor = ActorContext.actor();
        if (actor.name() == null || actor.name().isBlank() || !actor.authenticated()
                || com.shoppilot.tool.audit.AuditActions.SYSTEM_ACTOR.equals(actor.name())) {
            throw new IllegalStateException("平台建店必须具名且 authenticated=true");
        }
        if (tenants.findById(request.tenantId()).isPresent()) {
            throw new TenantCatalogService.TenantExists();
        }
        Instant now = Instant.now();
        Tenant tenant = tenants.save(new Tenant(request.tenantId(), request.name(), request.rateLimitQps(),
                Tenant.STATUS_DRAFT, request.domain(), null, null, now));

        String adminUsername = request.adminUsername().trim();
        String unusable = encoder.encode(activation.newCode());
        UserAccount admin = new UserAccount(newAccountId(), tenant.getId(), adminUsername, unusable,
                UserRole.ADMIN, null,
                request.adminDisplayName() == null || request.adminDisplayName().isBlank()
                        ? adminUsername : request.adminDisplayName().trim(), now);
        ActivationTicket ticket = activation.issueForNewAccount(admin, now);
        accounts.save(admin);

        audit.publish(AuditActions.TENANT_CREATED, "TENANT", tenant.getId(), actor,
                "domain=" + tenant.getDomain() + " status=DRAFT adminUsername=" + adminUsername);
        audit.publish(AuditActions.IDENTITY_ACCOUNT_CREATED, "USER", admin.getId(), actor,
                "role=ADMIN method=activation_code");
        platformAudit.publish(AuditActions.PLATFORM_TENANT_CREATED, "TENANT", tenant.getId(), actor,
                "domain=" + tenant.getDomain() + " status=DRAFT");

        return new TenantView(tenant.getId(), tenant.getName(), tenant.getDomain(), tenant.getStatus(),
                tenant.getRateLimitQps(), tenant.getBusiness(), tenant.getGuarantees(), tenant.getUpdatedAt(), ticket);
    }

    @Transactional
    public TenantView setStatus(String tenantId, TenantStatusRequest request) {
        String status = request.status();
        if (!Tenant.STATUS_ACTIVE.equals(status) && !Tenant.STATUS_DISABLED.equals(status)) {
            throw new IllegalArgumentException("状态只允许 ACTIVE / DISABLED");
        }
        Actor actor = ActorContext.actor();
        if (actor.name() == null || actor.name().isBlank() || !actor.authenticated()
                || com.shoppilot.tool.audit.AuditActions.SYSTEM_ACTOR.equals(actor.name())) {
            throw new IllegalStateException("平台改状态必须具名且 authenticated=true");
        }
        Tenant tenant = tenants.findById(tenantId).orElseThrow(() -> new IllegalArgumentException("租户不存在"));
        tenant.setStatus(status);
        tenants.save(tenant);
        String tenantAction = Tenant.STATUS_ACTIVE.equals(status)
                ? AuditActions.TENANT_ACTIVATED : AuditActions.TENANT_DISABLED;
        String platformAction = Tenant.STATUS_ACTIVE.equals(status)
                ? AuditActions.PLATFORM_TENANT_ACTIVATED : AuditActions.PLATFORM_TENANT_DISABLED;
        audit.publish(tenantAction, "TENANT", tenantId, actor, "status=" + status);
        platformAudit.publish(platformAction, "TENANT", tenantId, actor, "status=" + status);
        return new TenantView(tenant.getId(), tenant.getName(), tenant.getDomain(), tenant.getStatus(),
                tenant.getRateLimitQps(), tenant.getBusiness(), tenant.getGuarantees(), tenant.getUpdatedAt(), null);
    }

    @Transactional
    public void createWithFailure(TenantCreateRequest request) {
        create(request);
        throw new java.lang.RuntimeException("injected downstream failure");
    }

    private static String newAccountId() {
        return "U" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }
}

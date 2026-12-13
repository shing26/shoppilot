package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.domain.Tenant;
import com.shoppilot.bizmock.repo.TenantRepository;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import com.shoppilot.tool.tenant.TenantCreateRequest;
import com.shoppilot.tool.tenant.TenantStatusRequest;
import com.shoppilot.tool.tenant.TenantView;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 租户/店铺目录的**唯一写源**（B15-SP / ADR 0093 / D2）：biz-mock 的 tenants 表。
 *
 * <p>本类是非事务门面：先把会话 tenant 绑到目标租户，再委托 {@link TenantWriteService} 落笔。
 * 之所以要拆成两个 bean，是因为 Hibernate 的 CurrentTenantIdentifierResolver 在事务开启时
 * 就固定 session 的 tenant；在事务方法体内改上下文来不及，会把 @TenantId 行写到 PLATFORM 会话上。
 * 平台不作租户（D4），所以这层切换是平台写租户数据的必经之门。
 */
@Service
public class TenantCatalogService {

    private static final Pattern TENANT_ID = Pattern.compile("^T[0-9]{3,6}$");

    private final TenantRepository tenants;
    private final TenantWriteService writer;

    public TenantCatalogService(TenantRepository tenants, TenantWriteService writer) {
        this.tenants = tenants;
        this.writer = writer;
    }

    /** 公共目录：只返回 ACTIVE 的三格，仅网关匿名调用。 */
    @Transactional(readOnly = true)
    public List<TenantCatalogEntry> catalog() {
        return tenants.findByStatusOrderByIdAsc(Tenant.STATUS_ACTIVE).stream()
                .map(t -> new TenantCatalogEntry(t.getId(), t.getName(), t.getDomain()))
                .toList();
    }

    /** 平台列表：含 DRAFT/DISABLED 的完整视图（无 activation）。 */
    @Transactional(readOnly = true)
    public List<TenantView> listForPlatform() {
        return tenants.findAll().stream()
                .sorted(Comparator.comparing(Tenant::getId))
                .map(t -> new TenantView(t.getId(), t.getName(), t.getDomain(), t.getStatus(),
                        t.getRateLimitQps(), t.getBusiness(), t.getGuarantees(), t.getUpdatedAt(), null))
                .toList();
    }

    /** 店铺资料：非 ACTIVE 返回 empty（调用方回 404）；目录不可达由网关侧判 502。 */
    @Transactional(readOnly = true)
    public java.util.Optional<TenantView> profile(String tenantId) {
        return tenants.findById(tenantId).filter(Tenant::active).map(t ->
                new TenantView(t.getId(), t.getName(), t.getDomain(), t.getStatus(), t.getRateLimitQps(),
                        t.getBusiness(), t.getGuarantees(), t.getUpdatedAt(), null));
    }

    /** 供网关内部消费的目录读数（含状态/配额，不匿名外泄 guarantees）。 */
    @Transactional(readOnly = true)
    public java.util.Optional<Tenant> find(String tenantId) {
        return tenants.findById(tenantId);
    }

    /** 建店 + 首管理员（同一事务，全部具名 actor）：先绑目标租户再进事务。 */
    public TenantView create(TenantCreateRequest request) {
        validate(request);
        requireNamedActor("平台建店");
        return inTenant(request.tenantId(), () -> writer.create(request));
    }

    /** 启停：同事务双写租户审计 + 平台审计，actor 具名。 */
    public TenantView setStatus(String tenantId, TenantStatusRequest request) {
        if (request.status() == null || request.status().isBlank()) {
            throw new IllegalArgumentException("状态不能为空");
        }
        requireNamedActor("平台改状态");
        return inTenant(tenantId, () -> writer.setStatus(tenantId, request));
    }

    /** 测试缝：注入事务失败以验五处全回滚（契约 AC2）。 */
    public TenantView createWithFailure(TenantCreateRequest request) {
        validate(request);
        requireNamedActor("平台建店");
        return inTenant(request.tenantId(), () -> {
            writer.createWithFailure(request);
            return null;
        });
    }

    /** 在目标租户上下文中执行写入；写完后恢复原上下文，绝不把平台身份留在 ThreadLocal 里。 */
    private <T> T inTenant(String tenantId, java.util.function.Supplier<T> work) {
        String previous = TenantContextHolder.tenantIdOrNull();
        try {
            TenantContextHolder.set(tenantId, null);
            return work.get();
        } finally {
            TenantContextHolder.set(previous, null);
        }
    }

    private static void requireNamedActor(String action) {
        var actor = ActorContext.actor();
        if (actor.name() == null || actor.name().isBlank() || !actor.authenticated()
                || com.shoppilot.tool.audit.AuditActions.SYSTEM_ACTOR.equals(actor.name())) {
            throw new IllegalStateException(action + "必须具名且 authenticated=true");
        }
    }

    private static void validate(TenantCreateRequest request) {
        if (request.tenantId() == null || !TENANT_ID.matcher(request.tenantId()).matches()) {
            throw new IllegalArgumentException("tenantId 格式不合法");
        }
        if (request.name() == null || request.name().isBlank() || request.name().trim().length() > 64) {
            throw new IllegalArgumentException("店名不合法");
        }
        if (request.domain() == null || (!Tenant.DOMAIN_ECOMMERCE.equals(request.domain())
                && !Tenant.DOMAIN_HOTEL.equals(request.domain()))) {
            throw new IllegalArgumentException("domain 必须为 ECOMMERCE 或 HOTEL");
        }
        if (request.rateLimitQps() < 1 || request.rateLimitQps() > 10000) {
            throw new IllegalArgumentException("rateLimitQps 超出范围");
        }
        if (request.adminUsername() == null || request.adminUsername().isBlank()
                || request.adminUsername().trim().length() > 64) {
            throw new IllegalArgumentException("adminUsername 不合法");
        }
    }

    public static class TenantExists extends RuntimeException {
        public TenantExists() {
            super("租户号已存在");
        }
    }
}

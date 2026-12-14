package com.shoppilot.gateway.web;

import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.channel.ChannelContext;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ratelimit.RateLimitService;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 入站准入的单一实现（ADR 0035 的"拆出归一层"；CODE_MAP 预告的 ChatAdmission）。
 *
 * <p>四条入站路径（/chat、/chat/stream、/webhook/{channel}、/email）共用它：
 * 请求计数、渠道计数、限流判定与"被限流也留可查工单"的落单窗口都在这一处，
 * 新增准入规则只改这里，不出现第四条会漏改的分支。
 *
 * <p>B15-SP / D2 fail-closed：生产装配（5 参）在限流**之前**查租户目录——
 * ACTIVE 放行；DRAFT/DISABLED 拒绝且不建会话/工单；目录不可达 → 503
 * {@code tenant.catalog.unavailable}，同样不建会话/工单。既有 4 参构造器保留供测试兼容
 * （catalog=null 时行为与从前逐字一致），生产用 5 参。
 */
@Component
public class ChatAdmission {

    /** 目录不可达的拒绝码（AC7 / §3.3）：控制器据此映射 503，而不是限流 429。 */
    public static final String CATALOG_UNAVAILABLE = "tenant.catalog.unavailable";
    /** 租户未启用/不存在的拒绝码：契约只要求「拒绝」，状态码维持既有拒绝口径。 */
    public static final String TENANT_NOT_ACTIVE = "tenant.not_active";

    private final CacheService cacheService;
    private final RateLimitService rateLimit;
    private final FallbackService fallbackService;
    private final MeterRegistry registry;
    private final TenantCatalogClient catalog;

    /** 既有 4 参构造器：测试兼容，目录检查关闭，行为不变。 */
    public ChatAdmission(CacheService cacheService, RateLimitService rateLimit, FallbackService fallbackService,
                         MeterRegistry registry) {
        this(cacheService, rateLimit, fallbackService, registry, null);
    }

    /** 生产构造器（5 参）：接唯一写源的目录客户端。 */
    @Autowired
    public ChatAdmission(CacheService cacheService, RateLimitService rateLimit, FallbackService fallbackService,
                         MeterRegistry registry, TenantCatalogClient catalog) {
        this.cacheService = cacheService;
        this.rateLimit = rateLimit;
        this.fallbackService = fallbackService;
        this.registry = registry;
        this.catalog = catalog;
    }

    /** 目录裁决：null=未装配（旧行为）；否则为拒绝码（如 tenant.catalog.unavailable / tenant.not_active）。 */
    public String checkCatalog(String tenantId) {
        if (catalog == null || tenantId == null || tenantId.isBlank()) {
            return null;
        }
        try {
            if (catalog.active(tenantId).isEmpty()) {
                return TENANT_NOT_ACTIVE;
            }
        } catch (TenantCatalogClient.Unavailable unavailable) {
            return CATALOG_UNAVAILABLE;
        }
        return null;
    }

    public Guard check(HttpServletRequest request, String query) {
        cacheService.recordRequest();
        registry.counter("shoppilot_channel_requests_total", "channel", ChannelContext.current().label()).increment();
        String tenantId = TenantContext.tenantId();
        // D2 fail-closed：先查目录再限流；目录拒绝时绝不建会话/工单。
        String catalogRejection = checkCatalog(tenantId);
        if (catalogRejection != null) {
            return new Guard(null, null, catalogRejection);
        }
        RateLimitService.Decision decision = rateLimit.tryAcquire(tenantId, TenantContext.customerId(),
                request.getRemoteAddr());
        if (decision.allowed()) {
            return new Guard(decision, null, null);
        }
        TenantContext.Identity identity = TenantContext.current();
        String ticketId = fallbackService.escalateRateLimited(query, identity.tenantId(), identity.customerId())
                .orElse(null);
        return new Guard(decision, ticketId, null);
    }

    /** @param ticketId 被限流时留下的可查工单（ADR 0009 的落单窗口），放行时为 null
     *  @param catalogRejection 目录 fail-closed 拒绝码；非 null 时 allowed()=false 且不建工单 */
    public record Guard(RateLimitService.Decision decision, String ticketId, String catalogRejection) {

        public Guard(RateLimitService.Decision decision, String ticketId) {
            this(decision, ticketId, null);
        }

        public boolean allowed() {
            return decision != null && decision.allowed() && catalogRejection == null;
        }

        public boolean catalogRejected() {
            return catalogRejection != null;
        }

        public long retryAfterMs() {
            return decision == null ? 0 : decision.retryAfterMs();
        }
    }
}

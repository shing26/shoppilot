package com.shoppilot.gateway.config;

import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.scenario.ScenarioPackService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 租户行业登记（round33 / ADR 0067）。
 *
 * <p>行业不是从店铺名或买家问句猜出来的：它必须显式登记。未登记租户返回
 * {@link Domain#UNKNOWN}，检索层据此只看本租户规则，不继承平台电商政策。
 */
@Component
public class TenantDomainRegistry {

    private final Map<String, String> configured;
    private final ScenarioPackService scenarios;

    public TenantDomainRegistry(GatewayProperties properties) {
        this(properties, ScenarioPackService.empty());
    }

    @Autowired
    public TenantDomainRegistry(GatewayProperties properties, ScenarioPackService scenarios) {
        GatewayProperties.TenantDomains tenantDomains = properties.tenantDomains();
        this.configured = tenantDomains == null || tenantDomains.domains() == null
                ? Map.of()
                : Map.copyOf(tenantDomains.domains());
        this.scenarios = scenarios;
    }

    public Domain resolve(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return Domain.UNKNOWN;
        }
        // D2-A：DB 有该租户 → DB 的 domain 胜出（唯一写源）。
        com.shoppilot.gateway.tenant.TenantCatalogClient catalog = this.catalog;
        if (catalog != null) {
            try {
                var fromDb = catalog.any(tenantId);
                if (fromDb.isPresent()) {
                    return Domain.from(fromDb.get().domain());
                }
                return Domain.UNKNOWN;
            } catch (RuntimeException unavailable) {
                // 目录不可达不改变既有静态回退语义（域解析不是授权判断）。
            }
        }
        Domain fromPack = scenarios.domainFor(tenantId);
        if (fromPack != null) {
            return fromPack;
        }
        return Domain.from(configured.get(tenantId));
    }

    /** D2-A：可选注入目录客户端；既有构造器不注入，行为逐字不变。 */
    private com.shoppilot.gateway.tenant.TenantCatalogClient catalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCatalog(com.shoppilot.gateway.tenant.TenantCatalogClient catalog) {
        this.catalog = catalog;
    }
}

package com.shoppilot.tool.tenant;

/** 公共店铺目录条目（B15-SP）：只含匿名可见的三格，仅 ACTIVE 出现。 */
public record TenantCatalogEntry(String tenantId, String name, String domain) {
}

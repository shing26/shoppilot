package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * B15-SP / ADR 0093 / AC4、AC5、AC7：公共店铺目录只含 ACTIVE 的 {tenantId,name,domain}；
 * biz-mock 不可达 → 502 fail-closed，无静态回退。
 */
class StoreCatalogControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);
    private final ApiErrorWriter errors = new ApiErrorWriter(JSON);

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new StoreCatalogController(catalog, errors)).build();
    }

    @Test
    @DisplayName("目录成功 → 200，只含 ACTIVE 三格")
    void catalogSuccess() throws Exception {
        when(catalog.catalog()).thenReturn(List.of(
                new TenantCatalogEntry("T001", "星选生活旗舰店", "ECOMMERCE"),
                new TenantCatalogEntry("T004", "云栖酒店", "HOTEL")));

        MvcResult result = mvc().perform(get("/api/v1/support/store-catalog")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body).hasSize(2);
        assertThat(body.path(0).path("tenantId").asText()).isEqualTo("T001");
        assertThat(body.path(0).path("name").asText()).isEqualTo("星选生活旗舰店");
        assertThat(body.path(0).path("domain").asText()).isEqualTo("ECOMMERCE");
        // 公共目录不暴露配额/账号等内部字段
        assertThat(body.path(0).has("rateLimitQps")).isFalse();
    }

    @Test
    @DisplayName("空目录 → 200 空数组")
    void emptyCatalog() throws Exception {
        when(catalog.catalog()).thenReturn(List.of());

        MvcResult result = mvc().perform(get("/api/v1/support/store-catalog")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(result.getResponse().getContentAsString())).isEmpty();
    }

    @Test
    @DisplayName("Unavailable → 502 downstream_unreachable，不含静态硬编码卡")
    void catalogUnavailableIsBadGateway() throws Exception {
        when(catalog.catalog()).thenThrow(new TenantCatalogClient.Unavailable());

        MvcResult result = mvc().perform(get("/api/v1/support/store-catalog")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        String body = result.getResponse().getContentAsString();
        assertThat(JSON.readTree(body).path("code").asText()).isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
        assertThat(body).doesNotContain("T001").doesNotContain("T002");
    }
}

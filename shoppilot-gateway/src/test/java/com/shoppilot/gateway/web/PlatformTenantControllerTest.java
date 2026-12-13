package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.tenant.TenantAdminClient;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import com.shoppilot.tool.tenant.TenantView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B15-SP / ADR 0093 / AC1、AC2、AC7：平台建店/启停/列表与事务失败缝。
 *
 * <p>写操作带具名 operator（PlatformContext.username），下游不可达 → 502，零本地副作用。
 */
class PlatformTenantControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final TenantAdminClient admin = mock(TenantAdminClient.class);
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);
    private final ApiErrorWriter errors = new ApiErrorWriter(JSON);

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new PlatformTenantController(admin, catalog, errors)).build();
    }

    @BeforeEach
    void context() {
        PlatformContext.set(new PlatformContext.Identity("OP-1", "platform-admin", "conv", 1));
    }

    @AfterEach
    void clear() {
        PlatformContext.clear();
    }

    @Test
    @DisplayName("GET /tenants：平台上下文下列出全量目录（含 DRAFT），200")
    void listTenants() throws Exception {
        when(catalog.full()).thenReturn(List.of(
                new TenantView("T900", "新店", "ECOMMERCE", "DRAFT", 50, "综合", "无")));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/tenants")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path(0).path("tenantId").asText())
                .isEqualTo("T900");
    }

    @Test
    @DisplayName("GET /tenants 下游不可达（Unavailable）→ 502")
    void listTenantsUnavailable() throws Exception {
        when(catalog.full()).thenThrow(new TenantCatalogClient.Unavailable());

        MvcResult result = mvc().perform(get("/api/v1/support/platform/tenants")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("POST /tenants：201 且带具名 operator 转发")
    void createTenant() throws Exception {
        when(admin.create(any(), anyString())).thenReturn(new TenantAdminClient.Result(201,
                JSON.readTree("{\"tenantId\":\"T901\",\"status\":\"DRAFT\",\"adminUsername\":\"owner1\"}"),
                "ok", null, null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/tenants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"name\":\"新店\",\"domain\":\"ECOMMERCE\","
                                + "\"rateLimitQps\":50,\"adminUsername\":\"owner1\",\"adminDisplayName\":\"店主\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("tenantId").asText()).isEqualTo("T901");
        verify(admin).create(any(), eq("platform-admin"));
    }

    @Test
    @DisplayName("POST /tenants 重复 tenantId（409）→ 409 tenant.exists")
    void createTenantConflict() throws Exception {
        when(admin.create(any(), anyString()))
                .thenReturn(new TenantAdminClient.Result(409, null, "租户已存在", "tenant.exists", null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/tenants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"name\":\"新店\",\"domain\":\"ECOMMERCE\","
                                + "\"rateLimitQps\":50,\"adminUsername\":\"owner1\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("tenant.exists");
    }

    @Test
    @DisplayName("POST /tenants/fail：事务失败缝 → 502 downstream_unreachable，不返回半成品")
    void createFailSeam() throws Exception {
        when(admin.createFail(any(), anyString()))
                .thenReturn(new TenantAdminClient.Result(0, null, "业务系统不可达", null, null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/tenants/fail")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T902\",\"name\":\"新店\",\"domain\":\"ECOMMERCE\","
                                + "\"rateLimitQps\":50,\"adminUsername\":\"owner2\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("POST /tenants/{id}/status：状态变更 200")
    void changeStatus() throws Exception {
        when(admin.setStatus(eq("T901"), any(), anyString()))
                .thenReturn(new TenantAdminClient.Result(200,
                        JSON.readTree("{\"tenantId\":\"T901\",\"status\":\"ACTIVE\"}"), "ok", null, null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/tenants/T901/status")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"ACTIVE\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        verify(admin).setStatus(eq("T901"), any(), eq("platform-admin"));
    }
}

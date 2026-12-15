package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.identity.PlatformOperatorClient;
import com.shoppilot.gateway.tenant.PlatformAuditClient;
import com.shoppilot.tool.audit.PlatformAuditView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B15-SP / ADR 0093 / AC9、AC13：平台账号 me/status/password 与平台审计转发。
 */
class PlatformOperatorControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final PlatformOperatorClient client = mock(PlatformOperatorClient.class);
    private final PlatformAuditClient audit = mock(PlatformAuditClient.class);
    private final ApiErrorWriter errors = new ApiErrorWriter(JSON);

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new PlatformOperatorController(client, audit, errors)).build();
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
    @DisplayName("GET /operators/me：从 PlatformContext 取 operatorId 回读，200")
    void me() throws Exception {
        when(client.operator("OP-1")).thenReturn(new PlatformOperatorClient.Result(200,
                JSON.readTree("{\"id\":\"OP-1\",\"username\":\"platform-admin\",\"status\":\"ACTIVE\"}"),
                "ok", null, null));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/operators/me")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("id").asText()).isEqualTo("OP-1");
        verify(client).operator("OP-1");
    }

    @Test
    @DisplayName("POST /operators/{id}/status：带具名 actor 转发")
    void setStatus() throws Exception {
        when(client.setStatus(eq("OP-2"), anyBoolean(), anyString()))
                .thenReturn(new PlatformOperatorClient.Result(200,
                        JSON.readTree("{\"id\":\"OP-2\",\"status\":\"DISABLED\"}"), "ok", null, null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/operators/OP-2/status")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"active\":false}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        verify(client).setStatus("OP-2", false, "platform-admin");
    }

    @Test
    @DisplayName("POST /operators/{id}/password：带具名 actor 转发，响应不含口令")
    void changePassword() throws Exception {
        when(client.changePassword(eq("OP-1"), anyString(), anyString()))
                .thenReturn(new PlatformOperatorClient.Result(200,
                        JSON.readTree("{\"changed\":true,\"passwordVersion\":2}"), "ok", null, null));

        MvcResult result = mvc().perform(post("/api/v1/support/platform/operators/OP-1/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"newPassword\":\"fixture-new-password\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        verify(client).changePassword("OP-1", "fixture-new-password", "platform-admin");
        assertThat(result.getResponse().getContentAsString()).doesNotContain("fixture-new-password");
    }

    @Test
    @DisplayName("GET /audit：平台审计经平台令牌可读，actor 具名且 authenticated=true")
    void audit() throws Exception {
        when(audit.recent(any(), any(), eq(50))).thenReturn(List.of(
                new PlatformAuditView("EV-1", "PLATFORM_TENANT_CREATE", "tenant", "T901",
                        "platform-admin", true, "detail", Instant.now())));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/audit")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode row = JSON.readTree(result.getResponse().getContentAsString()).path(0);
        assertThat(row.path("actor").asText()).isEqualTo("platform-admin");
        assertThat(row.path("actorAuthenticated").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("GET /audit 下游不可达 → 502")
    void auditUnavailable() throws Exception {
        when(audit.recent(any(), any(), eq(50))).thenThrow(new RuntimeException("down"));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/audit")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("GET /audit：action+operator+objectId 组合参数原样转发")
    void auditForwardsCombinedFilters() throws Exception {
        when(audit.recent(eq("PLATFORM_TENANT_CREATED"), eq("ops-admin"), eq("T901"), eq(50))).thenReturn(List.of(
                new PlatformAuditView("EV-2", "PLATFORM_TENANT_CREATED", "TENANT", "T901",
                        "ops-admin", true, "domain=ECOMMERCE", Instant.now())));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/audit")
                        .param("action", "PLATFORM_TENANT_CREATED")
                        .param("operator", "ops-admin")
                        .param("objectId", "T901")
                        .param("limit", "50"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode row = JSON.readTree(result.getResponse().getContentAsString()).path(0);
        assertThat(row.path("objectId").asText()).isEqualTo("T901");
        verify(audit).recent("PLATFORM_TENANT_CREATED", "ops-admin", "T901", 50);
    }

    @Test
    @DisplayName("GET /audit：objectId 下游不可达 → 502")
    void auditWithObjectIdUnavailable() throws Exception {
        when(audit.recent(any(), any(), eq("T901"), eq(50))).thenThrow(new RuntimeException("down"));

        MvcResult result = mvc().perform(get("/api/v1/support/platform/audit").param("objectId", "T901"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }
}

package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.identity.AccountController;
import com.shoppilot.gateway.identity.IdentityClient;
import com.shoppilot.gateway.identity.JwtService;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.tenant.TenantAdminClient;
import com.shoppilot.tool.identity.AccountView;
import com.shoppilot.tool.identity.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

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
 * B15-SP / ADR 0093 / AC6：员工列表与建坐席。
 *
 * <p>租户 ADMIN 只看本租户 AGENT/ADMIN，无哈希/邀请码；只能建 AGENT；
 * STAFF 能力只在 /auth/me 投影给 ADMIN（AGENT 看不到）。
 */
class AccountControllerStaffTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000005";

    private final IdentityClient identity = mock(IdentityClient.class);
    private final JwtService jwt = new JwtService(FAKE_SECRET);
    private final TenantAdminClient admin = mock(TenantAdminClient.class);

    private MockMvc mvc() {
        AccountController controller = new AccountController(identity, jwt, new ApiErrorWriter(JSON));
        ReflectionTestUtils.setField(controller, "tenantAdmin", admin);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void clear() {
        RequestTrace.clear();
    }

    private String adminToken() {
        return jwt.issue("T001", "C001", UserRole.ADMIN, "U-admin", "admin1");
    }

    @Test
    @DisplayName("GET /auth/accounts：ADMIN 拿到本租户员工列表，无哈希/邀请码")
    void staffListForAdmin() throws Exception {
        when(admin.staff("T001")).thenReturn(new TenantAdminClient.Result(200,
                JSON.readTree("[{\"accountId\":\"U-1\",\"tenantId\":\"T001\",\"username\":\"agent1\","
                        + "\"role\":\"AGENT\",\"active\":true,\"pendingActivation\":false}]"),
                "ok", null, null));

        MvcResult result = mvc().perform(get("/auth/accounts").header("Authorization", "Bearer " + adminToken()))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString();
        JsonNode list = JSON.readTree(body);
        assertThat(list.path(0).path("username").asText()).isEqualTo("agent1");
        assertThat(body).doesNotContain("passwordHash").doesNotContain("activationToken").doesNotContain("code");
        verify(admin).staff("T001");
    }

    @Test
    @DisplayName("GET /auth/accounts：AGENT → 403")
    void staffListForAgentDenied() throws Exception {
        String token = jwt.issue("T001", "C001", UserRole.AGENT, "U-agent", "agent1");

        MvcResult result = mvc().perform(get("/auth/accounts").header("Authorization", "Bearer " + token))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("POST /auth/accounts：ADMIN 建坐席 → 201 透传真实形状的邀请码，actor 具名")
    void createStaff() throws Exception {
        // 下游形状按 biz-mock TenantAdminController.createStaff 现在实际返回的键构造（AC6）：
        // accountId/tenantId/username/role/displayName/active/pendingActivation/code/expiresAt。
        when(admin.createStaff(eq("T001"), any(), anyString()))
                .thenReturn(new TenantAdminClient.Result(201,
                        JSON.readTree("{\"accountId\":\"U-agent2\",\"tenantId\":\"T001\",\"username\":\"agent2\","
                                + "\"role\":\"AGENT\",\"displayName\":\"新坐席\",\"active\":true,"
                                + "\"pendingActivation\":true,\"code\":\"fixture-code\","
                                + "\"expiresAt\":\"2026-12-21T00:00:00Z\"}"),
                        "ok", null, null));

        MvcResult result = mvc().perform(post("/auth/accounts")
                        .header("Authorization", "Bearer " + adminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agent2\",\"displayName\":\"新坐席\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("accountId").asText()).isEqualTo("U-agent2");
        assertThat(body.path("code").asText()).isEqualTo("fixture-code");
        assertThat(body.path("expiresAt").asText()).isNotBlank();
        verify(admin).createStaff(eq("T001"), any(), eq("admin1"));
    }

    @Test
    @DisplayName("POST /auth/accounts：下游不可达 → 502")
    void createStaffUnreachable() throws Exception {
        when(admin.createStaff(anyString(), any(), anyString()))
                .thenReturn(new TenantAdminClient.Result(0, null, "业务系统不可达", null, null));

        MvcResult result = mvc().perform(post("/auth/accounts")
                        .header("Authorization", "Bearer " + adminToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agent2\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("/auth/me：ADMIN 能力含 STAFF，AGENT 不含 STAFF（且不含 TENANTS）")
    void staffCapabilityOnlyForAdmin() throws Exception {
        AccountView adminAccount = new AccountView("U-admin", "T001", "admin1", UserRole.ADMIN,
                null, "管理员", 0, true);
        when(identity.account("T001", "U-admin")).thenReturn(new IdentityClient.Attempt(200, adminAccount, null));

        MvcResult adminResult = mvc().perform(get("/auth/me").header("Authorization", "Bearer " + adminToken()))
                .andReturn();
        assertThat(adminResult.getResponse().getStatus()).isEqualTo(200);
        JsonNode adminBody = JSON.readTree(adminResult.getResponse().getContentAsString());
        assertThat(adminBody.path("capabilities").toString()).contains("\"staff\"").contains("\"tenants\"");

        String agentToken = jwt.issue("T001", "C001", UserRole.AGENT, "U-agent", "agent1");
        AccountView agentAccount = new AccountView("U-agent", "T001", "agent1", UserRole.AGENT,
                null, "坐席", 0, true);
        when(identity.account("T001", "U-agent")).thenReturn(new IdentityClient.Attempt(200, agentAccount, null));
        MvcResult agentResult = mvc().perform(get("/auth/me").header("Authorization", "Bearer " + agentToken))
                .andReturn();
        assertThat(agentResult.getResponse().getStatus()).isEqualTo(200);
        JsonNode agentBody = JSON.readTree(agentResult.getResponse().getContentAsString());
        assertThat(agentBody.path("capabilities").toString()).doesNotContain("staff").doesNotContain("tenants");
    }
}

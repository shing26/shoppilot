package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.identity.AccountController;
import com.shoppilot.gateway.identity.IdentityClient;
import com.shoppilot.gateway.identity.JwtService;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.tenant.TenantAdminClient;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B15-SP / ADR 0093 / AC3：一次性邀请码激活与重发。
 *
 * <p>{@code /auth/activate} 由持有人设置口令（码错/过期/已用分别 400/410/409）；
 * {@code /auth/accounts/{id}/activation} 重发后旧码立即失效（由 biz-mock 保证），
 * 这里钉网关对下游结果的翻译与 actor 传递。
 */
class AccountControllerActivationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000004";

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

    @Test
    @DisplayName("/auth/activate 正确码 + 合格口令 → 200，一次性邀请码明文不回显")
    void activateSuccess() throws Exception {
        when(admin.activate(any())).thenReturn(new TenantAdminClient.Result(200,
                JSON.readTree("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"activated\":true}"),
                "ok", null, null));

        MvcResult result = mvc().perform(post("/auth/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"username\":\"owner1\","
                                + "\"code\":\"fixture-invite-code\",\"newPassword\":\"a-strong-fixture-pass\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("activated").asBoolean()).isTrue();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("fixture-invite-code");
    }

    @Test
    @DisplayName("/auth/activate 弱口令（下游 400）→ 400，码不消费")
    void activateWeakPassword() throws Exception {
        when(admin.activate(any()))
                .thenReturn(new TenantAdminClient.Result(400, null, "口令不符合策略", "weak_password", null));

        MvcResult result = mvc().perform(post("/auth/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"code\":\"c\",\"newPassword\":\"short\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(400);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("weak_password");
    }

    @Test
    @DisplayName("/auth/activate 过期/已用码（下游 410）→ 410 Gone")
    void activateExpiredOrUsed() throws Exception {
        when(admin.activate(any()))
                .thenReturn(new TenantAdminClient.Result(410, null, "邀请码已失效", "expired", null));

        MvcResult result = mvc().perform(post("/auth/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"code\":\"c\",\"newPassword\":\"pass\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(410);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("expired");
    }

    @Test
    @DisplayName("/auth/activate 下游不可达 → 502")
    void activateUnreachable() throws Exception {
        when(admin.activate(any()))
                .thenReturn(new TenantAdminClient.Result(0, null, "业务系统不可达", null, null));

        MvcResult result = mvc().perform(post("/auth/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"code\":\"c\",\"newPassword\":\"pass\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("POST /auth/accounts/{id}/activation 重发：ADMIN 带具名 actor，旧码失效")
    void reissueActivation() throws Exception {
        when(admin.reissue(eq("T001"), eq("U-1"), anyString()))
                .thenReturn(new TenantAdminClient.Result(200,
                        JSON.readTree("{\"username\":\"agent1\",\"expiresAt\":\"2026-01-01T00:00:00Z\"}"),
                        "ok", null, null));

        String token = jwt.issue("T001", "C001", UserRole.ADMIN, "U-admin", "admin1");
        MvcResult result = mvc().perform(post("/auth/accounts/U-1/activation")
                        .header("Authorization", "Bearer " + token))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        verify(admin).reissue("T001", "U-1", "admin1");
    }

    @Test
    @DisplayName("POST /auth/accounts/{id}/activation 非 ADMIN → 403")
    void reissueRequiresAdmin() throws Exception {
        String token = jwt.issue("T001", "C001", UserRole.AGENT, "U-agent", "agent1");
        MvcResult result = mvc().perform(post("/auth/accounts/U-1/activation")
                        .header("Authorization", "Bearer " + token))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
    }
}

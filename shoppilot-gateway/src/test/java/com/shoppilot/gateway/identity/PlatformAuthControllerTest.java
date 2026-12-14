package com.shoppilot.gateway.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.web.ApiError;
import com.shoppilot.gateway.web.ApiErrorWriter;
import com.shoppilot.tool.identity.PlatformBootstrapRequest;
import com.shoppilot.tool.identity.PlatformLoginRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B15-SP / ADR 0093 / AC1、AC13：平台账号的公开入口——一次性 bootstrap、登录、锁定。
 *
 * <p>controller 层只负责翻译下游结果并签发平台令牌；bootstrap 的「表空才成功」与口令
 * BCrypt/锁定由 biz-mock 侧保证，这里用 mock client 钉网关的翻译与令牌形状。
 */
class PlatformAuthControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000002";
    private static final String FAKE_OPS_TOKEN = "unit-ops-token-placeholder";

    private final PlatformOperatorClient client = mock(PlatformOperatorClient.class);
    private final JwtService jwt = new JwtService(FAKE_SECRET);
    private final ApiErrorWriter errors = new ApiErrorWriter(JSON);
    private final GatewayProperties properties = mock(GatewayProperties.class);

    private MockMvc mvc() {
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(true, FAKE_OPS_TOKEN));
        return MockMvcBuilders.standaloneSetup(new PlatformAuthController(client, jwt, errors, properties)).build();
    }

    @AfterEach
    void clearTrace() {
        RequestTrace.clear();
    }

    @Test
    @DisplayName("bootstrap：ops token 有效 + 下游 201 → 201，ops token 原样转给下游，响应不含口令")
    void bootstrapSuccess() throws Exception {
        when(client.bootstrap(any(PlatformBootstrapRequest.class), anyString()))
                .thenReturn(new PlatformOperatorClient.Result(201,
                        JSON.readTree("{\"id\":\"OP-1\",\"username\":\"platform-admin\",\"status\":\"ACTIVE\"}"),
                        "ok", null, null));

        MvcResult result = mvc().perform(post("/auth/platform-bootstrap")
                        .header("X-Ops-Token", FAKE_OPS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture-password-not-real\",\"displayName\":\"平台管理员\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("platform-admin");
        assertThat(body).doesNotContain("fixture-password-not-real").doesNotContain("passwordHash");
        verify(client).bootstrap(any(PlatformBootstrapRequest.class), eq(FAKE_OPS_TOKEN));
    }

    @Test
    @DisplayName("bootstrap 第二次（下游 409）→ 409 platform.already_bootstrapped")
    void bootstrapSecondTimeIsConflict() throws Exception {
        when(client.bootstrap(any(), anyString()))
                .thenReturn(new PlatformOperatorClient.Result(409, null, "平台账号已初始化", "platform.exists", null));

        MvcResult result = mvc().perform(post("/auth/platform-bootstrap")
                        .header("X-Ops-Token", FAKE_OPS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\",\"displayName\":\"平台管理员\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("platform.already_bootstrapped");
    }

    @Test
    @DisplayName("bootstrap 缺/错 ops token → 403，下游零调用")
    void bootstrapRequiresOpsToken() throws Exception {
        MvcResult missing = mvc().perform(post("/auth/platform-bootstrap")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\"}"))
                .andReturn();
        MvcResult wrong = mvc().perform(post("/auth/platform-bootstrap")
                        .header("X-Ops-Token", "wrong-ops-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\"}"))
                .andReturn();

        assertThat(missing.getResponse().getStatus()).isEqualTo(403);
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);
        verify(client, org.mockito.Mockito.never()).bootstrap(any(), anyString());
    }

    @Test
    @DisplayName("bootstrap 下游不可达（status 0）→ 502 downstream_unreachable")
    void bootstrapUnreachable() throws Exception {
        when(client.bootstrap(any(), anyString()))
                .thenReturn(new PlatformOperatorClient.Result(0, null, "平台身份服务不可达", null, null));

        MvcResult result = mvc().perform(post("/auth/platform-bootstrap")
                        .header("X-Ops-Token", FAKE_OPS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.DOWNSTREAM_UNREACHABLE);
    }

    @Test
    @DisplayName("平台登录成功 → 200，签发平台令牌（scope=PLATFORM、无 tid/cid），响应不含口令")
    void platformLoginIssuesPlatformToken() throws Exception {
        when(client.login(any(PlatformLoginRequest.class)))
                .thenReturn(new PlatformOperatorClient.Result(200,
                        JSON.readTree("{\"id\":\"OP-1\",\"username\":\"platform-admin\",\"passwordVersion\":2}"),
                        "ok", null, null));

        MvcResult result = mvc().perform(post("/auth/platform/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture-password-not-real\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("scope").asText()).isEqualTo("PLATFORM");
        assertThat(body.path("operatorId").asText()).isEqualTo("OP-1");
        assertThat(body.path("username").asText()).isEqualTo("platform-admin");
        assertThat(body.path("expiresInSeconds").asLong()).isEqualTo(jwt.ttl().toSeconds());
        String token = body.path("token").asText();
        PlatformContext.Identity verified = jwt.verifyPlatform(token, "c").orElseThrow();
        assertThat(verified.operatorId()).isEqualTo("OP-1");
        assertThat(verified.passwordVersion()).isEqualTo(2);
        assertThat(jwt.verify(token, "c")).isEmpty();
        assertThat(result.getResponse().getContentAsString()).doesNotContain("fixture-password-not-real");
    }

    @Test
    @DisplayName("平台登录口令错（下游 401）→ 401")
    void platformLoginWrongPassword() throws Exception {
        when(client.login(any()))
                .thenReturn(new PlatformOperatorClient.Result(401, null, "用户名或口令不对", null, null));

        MvcResult result = mvc().perform(post("/auth/platform/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"wrong\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("message").asText())
                .isEqualTo("用户名或口令不对");
    }

    @Test
    @DisplayName("平台登录停用账号（下游 401）→ 401")
    void platformLoginDisabled() throws Exception {
        when(client.login(any()))
                .thenReturn(new PlatformOperatorClient.Result(401, null, "平台账号已停用", null, null));

        MvcResult result = mvc().perform(post("/auth/platform/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("平台登录 5 次失败锁定（下游 429）→ 429 + Retry-After + platform.login_locked")
    void platformLoginLocked() throws Exception {
        when(client.login(any()))
                .thenReturn(new PlatformOperatorClient.Result(429, null, "尝试过多，请稍后", null, 900L));

        MvcResult result = mvc().perform(post("/auth/platform/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(429);
        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("900");
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asText()).isEqualTo("platform.login_locked");
    }
}

package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.feedback.FeedbackService;
import com.shoppilot.gateway.identity.AuthFilter;
import com.shoppilot.gateway.identity.IdentityClient;
import com.shoppilot.gateway.identity.JwtService;
import com.shoppilot.gateway.identity.PlatformAuthController;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.identity.PlatformOperatorClient;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.ratelimit.RateLimitService;
import com.shoppilot.gateway.tenant.PlatformAuditClient;
import com.shoppilot.gateway.tenant.TenantAdminClient;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantCatalogEntry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.handler.MappedInterceptor;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B15-SP / ADR 0093 / §9 演示链：完整 HTTP 链走真过滤器 + 真拦截器 + 真控制器，
 * 只把对外下游（平台身份/租户写/目录/审计）mock 掉。
 *
 * <p>链：platform-bootstrap → platform/login → tenant create → activation → staff create → catalog。
 * 平台路径挂真 AuthFilter（验签 + 写 PlatformContext）与真 PlatformAuthInterceptor（status/pv 短 TTL 校验）。
 */
class PlatformOnboardingHttpTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000006";
    private static final String OPS_TOKEN = "unit-ops-token-placeholder";

    private final JwtService jwt = new JwtService(FAKE_SECRET);
    private final ApiErrorWriter errors = new ApiErrorWriter(JSON);
    private final PlatformOperatorClient operatorClient = mock(PlatformOperatorClient.class);
    private final TenantAdminClient admin = mock(TenantAdminClient.class);
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);
    private final PlatformAuditClient audit = mock(PlatformAuditClient.class);
    private final IdentityClient identity = mock(IdentityClient.class);
    private final GatewayProperties properties = mock(GatewayProperties.class);

    private MockMvc mvc() {
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(true, OPS_TOKEN));
        PlatformAuthController auth = new PlatformAuthController(operatorClient, jwt, errors, properties);
        PlatformTenantController tenants = new PlatformTenantController(admin, catalog, errors);
        PlatformOperatorController operators = new PlatformOperatorController(operatorClient, audit, errors);
        StoreCatalogController storeCatalog = new StoreCatalogController(catalog, errors);
        com.shoppilot.gateway.identity.AccountController accounts =
                new com.shoppilot.gateway.identity.AccountController(identity, jwt, errors);
        ReflectionTestUtils.setField(accounts, "tenantAdmin", admin);

        PlatformAuthInterceptor interceptor = new PlatformAuthInterceptor(operatorClient, errors);
        return MockMvcBuilders.standaloneSetup(auth, tenants, operators, storeCatalog, accounts)
                .addFilters(new AuthFilter(jwt, errors))
                .addInterceptors(new MappedInterceptor(
                        new String[]{"/api/v1/support/platform/**"}, interceptor))
                .build();
    }

    @AfterEach
    void clear() {
        RequestTrace.clear();
        TenantContextHolder.clear();
        PlatformContext.clear();
    }

    /** 只清 TenantContext（本测试不直接依赖它，但过滤器会写）。 */
    private static final class TenantContextHolder {
        static void clear() {
            com.shoppilot.gateway.identity.TenantContext.clear();
        }
    }

    @Test
    @DisplayName("完整链：bootstrap → login → 建店 → 激活 → 建坐席 → 公共目录，全绿")
    void fullOnboardingChain() throws Exception {
        // 平台拦截器要回读 operator = ACTIVE + pv=2（与登录令牌一致）
        when(operatorClient.operator("OP-1")).thenReturn(new PlatformOperatorClient.Result(200,
                JSON.readTree("{\"id\":\"OP-1\",\"status\":\"ACTIVE\",\"passwordVersion\":2}"), "ok", null, null));

        // 1. bootstrap
        when(operatorClient.bootstrap(any(), eq(OPS_TOKEN))).thenReturn(new PlatformOperatorClient.Result(201,
                JSON.readTree("{\"id\":\"OP-1\",\"username\":\"platform-admin\",\"status\":\"ACTIVE\"}"),
                "ok", null, null));
        MvcResult boot = mvc().perform(post("/auth/platform-bootstrap")
                        .header("X-Ops-Token", OPS_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture-pass\",\"displayName\":\"管理员\"}"))
                .andReturn();
        assertThat(boot.getResponse().getStatus()).isEqualTo(201);

        // 2. platform login
        when(operatorClient.login(any())).thenReturn(new PlatformOperatorClient.Result(200,
                JSON.readTree("{\"id\":\"OP-1\",\"username\":\"platform-admin\",\"passwordVersion\":2}"),
                "ok", null, null));
        MvcResult login = mvc().perform(post("/auth/platform/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"platform-admin\",\"password\":\"fixture-pass\"}"))
                .andReturn();
        assertThat(login.getResponse().getStatus()).isEqualTo(200);
        String platformToken = JSON.readTree(login.getResponse().getContentAsString()).path("token").asText();
        assertThat(jwt.verifyPlatform(platformToken, "c")).isPresent();

        // 3. tenant create（走真 AuthFilter + 真 PlatformAuthInterceptor）
        when(admin.create(any(), eq("platform-admin"))).thenReturn(new TenantAdminClient.Result(201,
                JSON.readTree("{\"tenantId\":\"T901\",\"status\":\"DRAFT\",\"adminUsername\":\"owner1\","
                        + "\"activation\":{\"code\":\"fixture-invite\",\"expiresAt\":\"2026-12-15T00:00:00Z\"}}"),
                "ok", null, null));
        MvcResult create = mvc().perform(post("/api/v1/support/platform/tenants")
                        .header("Authorization", "Bearer " + platformToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"name\":\"新店\",\"domain\":\"ECOMMERCE\","
                                + "\"rateLimitQps\":50,\"adminUsername\":\"owner1\",\"adminDisplayName\":\"店主\"}"))
                .andReturn();
        assertThat(create.getResponse().getStatus()).isEqualTo(201);
        assertThat(JSON.readTree(create.getResponse().getContentAsString()).path("tenantId").asText())
                .isEqualTo("T901");

        // 4. activation（首管理员用一次性码设口令）
        when(admin.activate(any())).thenReturn(new TenantAdminClient.Result(200,
                JSON.readTree("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"activated\":true}"),
                "ok", null, null));
        MvcResult activate = mvc().perform(post("/auth/activate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":\"T901\",\"username\":\"owner1\",\"code\":\"fixture-invite\","
                                + "\"newPassword\":\"a-strong-fixture-pass\"}"))
                .andReturn();
        assertThat(activate.getResponse().getStatus()).isEqualTo(200);

        // 5. staff create（ADMIN 令牌，ADMIN 能力含 STAFF）
        String adminToken = jwt.issue("T901", "owner1", com.shoppilot.tool.identity.UserRole.ADMIN,
                "U-owner", "owner1");
        // 下游用 biz-mock 现在实际返回的真实形状（AC6）：201 体自带一次性邀请码，网关原样透传。
        when(admin.createStaff(eq("T901"), any(), eq("owner1"))).thenReturn(new TenantAdminClient.Result(201,
                JSON.readTree("{\"accountId\":\"U-agent1\",\"tenantId\":\"T901\",\"username\":\"agent1\","
                        + "\"role\":\"AGENT\",\"displayName\":\"坐席\",\"active\":true,"
                        + "\"pendingActivation\":true,\"code\":\"fixture-agent-code\","
                        + "\"expiresAt\":\"2026-12-21T00:00:00Z\"}"),
                "ok", null, null));
        MvcResult staff = mvc().perform(post("/auth/accounts")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"agent1\",\"displayName\":\"坐席\"}"))
                .andReturn();
        assertThat(staff.getResponse().getStatus()).isEqualTo(201);
        JsonNode staffBody = JSON.readTree(staff.getResponse().getContentAsString());
        assertThat(staffBody.path("code").asText()).isEqualTo("fixture-agent-code");
        assertThat(staffBody.path("expiresAt").asText()).isNotBlank();

        // 6. 公共目录匿名可见（建店后 DB-first，无静态回退依赖）
        when(catalog.catalog()).thenReturn(List.of(
                new TenantCatalogEntry("T901", "新店", "ECOMMERCE")));
        MvcResult directory = mvc().perform(get("/api/v1/support/store-catalog")).andReturn();
        assertThat(directory.getResponse().getStatus()).isEqualTo(200);
        JsonNode catalogBody = JSON.readTree(directory.getResponse().getContentAsString());
        assertThat(catalogBody.path(0).path("tenantId").asText()).isEqualTo("T901");
    }

    @Test
    @DisplayName("租户令牌打平台端点 → 401（两类令牌不可互换）")
    void tenantTokenRejectedOnPlatformPath() throws Exception {
        String tenantToken = jwt.issue("T001", "C001", com.shoppilot.tool.identity.UserRole.ADMIN, "U-1", "admin1");

        MvcResult result = mvc().perform(get("/api/v1/support/platform/tenants")
                        .header("Authorization", "Bearer " + tenantToken))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("AC7 / HTTP：真实 AuthFilter + 真控制器，目录不可达 → /chat 503 + tenant.catalog.unavailable")
    void catalogUnavailableChatIs503OverHttp() throws Exception {
        CacheService cache = mock(CacheService.class);
        RateLimitService rateLimit = mock(RateLimitService.class);
        FallbackService fallback = mock(FallbackService.class);
        AgentStateMachine agent = mock(AgentStateMachine.class);
        TenantCatalogClient unreachable = mock(TenantCatalogClient.class);
        when(unreachable.active("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        ChatAdmission admission = new ChatAdmission(cache, rateLimit, fallback, new SimpleMeterRegistry(), unreachable);
        ChatController chat = new ChatController(agent, JSON, new SimpleMeterRegistry(), new PromptCatalog(),
                mock(FeedbackService.class), admission);
        String buyerToken = jwt.issue("T001", "C001", UserRole.BUYER, "U-buyer", "buyer1");

        MvcResult result = MockMvcBuilders.standaloneSetup(chat)
                .addFilters(new AuthFilter(jwt, errors))
                .build()
                .perform(post("/api/v1/support/chat")
                        .header("Authorization", "Bearer " + buyerToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"你好\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        assertThat(JSON.readTree(result.getResponse().getContentAsString()).path("code").asText())
                .isEqualTo("tenant.catalog.unavailable");
        assertThat(result.getResponse().getHeader("Retry-After")).isNull();
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
        verify(fallback, never()).escalateRateLimited(anyString(), anyString(), anyString());
        verify(agent, never()).run(any(), any(), any());
    }
}

package com.shoppilot.gateway.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.web.ApiErrorWriter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * B15-SP / ADR 0093 / AC1：AuthFilter 按路径前缀二选一验签。
 *
 * <p>平台路径只认平台令牌并写 {@link PlatformContext}；租户路径只认租户令牌并写
 * {@link TenantContext}；两类不可互换。公共目录匿名放行。finally 清两个上下文与 MDC。
 */
class AuthFilterPlatformTest {

    /** 显然伪造的测试密钥，仅用于本地 JWT 签名。 */
    private static final String FAKE_SECRET = "unit-test-fake-signing-key-0000000003";
    private final JwtService jwt = new JwtService(FAKE_SECRET);
    private final AuthFilter filter = new AuthFilter(jwt, new ApiErrorWriter(new ObjectMapper()));

    @AfterEach
    void wipe() {
        RequestTrace.clear();
        TenantContext.clear();
        PlatformContext.clear();
    }

    @Test
    @DisplayName("平台路径 + 有效平台令牌 → 放行，PlatformContext 绑定，TenantContext 不写")
    void platformTokenOnPlatformPathPasses() throws Exception {
        MockHttpServletRequest request = platformRequest(jwt.issuePlatform("OP-1", "platform-admin", 2));
        request.addHeader("X-Conversation-Id", "conv-p1");
        AtomicReference<PlatformContext.Identity> seen = new AtomicReference<>();
        AtomicReference<Boolean> tenantPresent = new AtomicReference<>();

        assertThat(doFilter(request, (req, res) -> {
            seen.set(PlatformContext.current());
            tenantPresent.set(TenantContext.present());
        })).isEqualTo(200);

        assertThat(seen.get()).isNotNull();
        assertThat(seen.get().operatorId()).isEqualTo("OP-1");
        assertThat(seen.get().username()).isEqualTo("platform-admin");
        assertThat(seen.get().passwordVersion()).isEqualTo(2);
        assertThat(seen.get().conversationId()).isEqualTo("conv-p1");
        assertThat(tenantPresent.get()).isFalse();
        // 出过滤器必须清干净
        assertThat(PlatformContext.present()).isFalse();
        assertThat(MDC.get(RequestTrace.PLATFORM_OPERATOR)).isNull();
    }

    @Test
    @DisplayName("平台路径 + 租户令牌 → 401，不进入业务链")
    void tenantTokenOnPlatformPathRejected() throws Exception {
        MockHttpServletRequest request = platformRequest(jwt.issue("T001", "C001",
                com.shoppilot.tool.identity.UserRole.ADMIN, "U-1", "admin1"));
        AtomicReference<Boolean> chained = new AtomicReference<>(false);

        assertThat(doFilter(request, (req, res) -> chained.set(true))).isEqualTo(401);
        assertThat(chained.get()).isFalse();
        assertThat(PlatformContext.present()).isFalse();
    }

    @Test
    @DisplayName("平台路径 + 过期平台令牌 → 401")
    void expiredPlatformTokenRejected() throws Exception {
        String expired = jwt.issuePlatform("OP-1", "platform-admin", 1, java.time.Duration.ofSeconds(-30));
        assertThat(doFilter(platformRequest(expired), (req, res) -> {
        })).isEqualTo(401);
    }

    @Test
    @DisplayName("租户聊天路径 + 平台令牌 → 401")
    void platformTokenOnTenantPathRejected() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/support/chat");
        request.addHeader("Authorization", "Bearer " + jwt.issuePlatform("OP-1", "platform-admin", 1));

        assertThat(doFilter(request, (req, res) -> {
        })).isEqualTo(401);
        assertThat(TenantContext.present()).isFalse();
    }

    @Test
    @DisplayName("公共店铺目录匿名放行，不写任何身份上下文")
    void storeCatalogAnonymousPasses() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/support/store-catalog");
        AtomicReference<Boolean> chained = new AtomicReference<>(false);

        assertThat(doFilter(request, (req, res) -> chained.set(true))).isEqualTo(200);
        assertThat(chained.get()).isTrue();
        assertThat(TenantContext.present()).isFalse();
        assertThat(PlatformContext.present()).isFalse();
    }

    @Test
    @DisplayName("401 三条返回路径都清场：平台拒绝后线程上无 trace/operator 坐标")
    void rejectionLeavesNoContext() throws Exception {
        MockHttpServletRequest noToken = new MockHttpServletRequest("GET", "/api/v1/support/platform/tenants");
        assertThat(doFilter(noToken, (req, res) -> {
        })).isEqualTo(401);
        assertThat(MDC.get(RequestTrace.TRACE_ID)).isNull();
        assertThat(MDC.get(RequestTrace.PLATFORM_OPERATOR)).isNull();
        assertThat(PlatformContext.present()).isFalse();
    }

    private MockHttpServletRequest platformRequest(String token) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/support/platform/tenants");
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }

    private int doFilter(MockHttpServletRequest request, FilterChain chain) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response.getStatus();
    }
}

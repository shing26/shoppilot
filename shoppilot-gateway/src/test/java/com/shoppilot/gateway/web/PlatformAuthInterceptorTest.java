package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.identity.PlatformContext;
import com.shoppilot.gateway.identity.PlatformOperatorClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B15-SP / ADR 0093 / AC1、AC13：平台守卫每请求短 TTL 校验 operator status/pv。
 *
 * <p>停用或改密（pv 变化）后旧平台令牌被拒 401；校验失败立即失效本实例缓存，
 * 不让 TTL 内的旧 positive 继续放行。这里直接走 preHandle，operator 回读由 mock client 给。
 */
class PlatformAuthInterceptorTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private final PlatformOperatorClient client = mock(PlatformOperatorClient.class);
    private final PlatformAuthInterceptor interceptor = new PlatformAuthInterceptor(client, new ApiErrorWriter(JSON));

    @AfterEach
    void clearContext() {
        PlatformContext.clear();
    }

    @Test
    @DisplayName("缺 PlatformContext → 401，不查下游")
    void noPlatformContextRejected() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        boolean pass = interceptor.preHandle(new MockHttpServletRequest("GET", "/api/v1/support/platform/tenants"),
                response, new Object());

        assertThat(pass).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("ACTIVE + pv 一致 → 放行")
    void activeAndMatchingPvPasses() throws Exception {
        context("OP-1", 2);
        when(client.operator("OP-1")).thenReturn(result(200,
                "{\"id\":\"OP-1\",\"status\":\"ACTIVE\",\"passwordVersion\":2}"));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request(), response, new Object())).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("operator 停用（status != ACTIVE）→ 401")
    void disabledOperatorRejected() throws Exception {
        context("OP-1", 2);
        when(client.operator("OP-1")).thenReturn(result(200,
                "{\"id\":\"OP-1\",\"status\":\"DISABLED\",\"passwordVersion\":2}"));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request(), response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(JSON.readTree(response.getContentAsString()).path("code").asText())
                .isEqualTo(ApiError.UNAUTHORIZED);
    }

    @Test
    @DisplayName("pv 不匹配（改密后旧令牌）→ 401")
    void passwordVersionMismatchRejected() throws Exception {
        context("OP-1", 1);
        when(client.operator("OP-1")).thenReturn(result(200,
                "{\"id\":\"OP-1\",\"status\":\"ACTIVE\",\"passwordVersion\":2}"));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request(), response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("下游不可达（status 0）→ fail-closed 401")
    void unreachableOperatorCheckRejected() throws Exception {
        context("OP-1", 2);
        when(client.operator("OP-1")).thenReturn(new PlatformOperatorClient.Result(0, null, "不可达", null, null));

        MockHttpServletResponse response = new MockHttpServletResponse();

        assertThat(interceptor.preHandle(request(), response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("短 TTL 内重复请求命中缓存；校验失败后立即失效，下一次重新查下游")
    void cacheHitThenInvalidateOnFailure() throws Exception {
        context("OP-1", 2);
        when(client.operator("OP-1")).thenReturn(result(200,
                "{\"id\":\"OP-1\",\"status\":\"ACTIVE\",\"passwordVersion\":2}"));

        assertThat(interceptor.preHandle(request(), new MockHttpServletResponse(), new Object())).isTrue();
        assertThat(interceptor.preHandle(request(), new MockHttpServletResponse(), new Object())).isTrue();
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(1)).operator("OP-1");

        // 下游改为停用：TTL 内缓存的是旧 positive，但那是「上次结果有效」；本测试直接换身份触发失效
        PlatformContext.clear();
        context("OP-2", 2);
        when(client.operator(anyString())).thenReturn(result(200,
                "{\"status\":\"DISABLED\",\"passwordVersion\":2}"));
        assertThat(interceptor.preHandle(request(), new MockHttpServletResponse(), new Object())).isFalse();
        // 失败后缓存被 remove：同一 operator 再次请求会重新查下游
        when(client.operator("OP-2")).thenReturn(result(200,
                "{\"status\":\"ACTIVE\",\"passwordVersion\":2}"));
        assertThat(interceptor.preHandle(request(), new MockHttpServletResponse(), new Object())).isTrue();
    }

    private void context(String operatorId, int pv) {
        PlatformContext.set(new PlatformContext.Identity(operatorId, "platform-admin", "conv", pv));
    }

    private MockHttpServletRequest request() {
        return new MockHttpServletRequest("GET", "/api/v1/support/platform/tenants");
    }

    private PlatformOperatorClient.Result result(int status, String body) throws Exception {
        return new PlatformOperatorClient.Result(status, JSON.readTree(body), "ok", null, null);
    }
}

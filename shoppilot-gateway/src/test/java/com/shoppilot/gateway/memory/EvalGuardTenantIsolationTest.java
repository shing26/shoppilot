package com.shoppilot.gateway.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.web.ApiErrorWriter;
import com.shoppilot.gateway.web.OpsAuthorizationInterceptor;
import com.shoppilot.tool.identity.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F2 回归：评测面必须走平台守卫，且 outbox/审计查询只带本租户上下文。
 */
class EvalGuardTenantIsolationTest {

    private static final List<String> EVAL_PATHS = List.of(
            "/api/v1/support/ops/eval/reset",
            "/api/v1/support/ops/eval/refund-outbox",
            "/api/v1/support/ops/eval/audit",
            "/api/v1/support/ops/eval/summary-fault");

    private OpsAuthorizationInterceptor interceptor;
    private HttpClient http;
    private HttpResponse<String> upstream;
    private EvalController controller;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(true, "ops-token"));
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://biz-mock.test", "internal-token", Duration.ofSeconds(1), Duration.ofSeconds(1)));
        interceptor = new OpsAuthorizationInterceptor(properties, new ApiErrorWriter(new ObjectMapper()));

        http = mock(HttpClient.class);
        upstream = mock(HttpResponse.class);
        when(upstream.statusCode()).thenReturn(200);
        when(upstream.body()).thenReturn("[]");
        when(http.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(upstream);
        controller = new EvalController(http, new ObjectMapper(), properties, mock(ConversationMemoryService.class));
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("F2：租户 AGENT/ADMIN 无 X-Ops-Token 调 eval 路由一律 403")
    void evalRoutesRejectTenantStaffWithoutOpsToken() throws Exception {
        for (UserRole role : List.of(UserRole.AGENT, UserRole.ADMIN)) {
            for (String path : EVAL_PATHS) {
                TenantContext.set(new TenantContext.Identity(
                        "T002", "C001", "conv-1", role, "U0002", role.name().toLowerCase()));
                MockHttpServletResponse response = new MockHttpServletResponse();
                assertFalse(interceptor.preHandle(request(path, null), response, new Object()), path);
                assertEquals(403, response.getStatus(), path);
            }
        }
    }

    @Test
    @DisplayName("F2：平台 X-Ops-Token 可放行 eval 路由")
    void evalRoutesAllowOpsToken() throws Exception {
        for (String path : EVAL_PATHS) {
            assertTrue(interceptor.preHandle(request(path, "ops-token"),
                    new MockHttpServletResponse(), new Object()), path);
        }
    }

    @Test
    @DisplayName("F2：refund-outbox 代理把已验签租户透传给下游，不暴露跨租户入口")
    void refundOutboxForwardsVerifiedTenant() throws Exception {
        TenantContext.set(new TenantContext.Identity(
                "T002", "C001", "conv-1", UserRole.AGENT, "A2", "agent"));

        ResponseEntity<String> response = controller.refundOutbox("90002");

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(captor.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        HttpRequest sent = captor.getValue();
        assertTrue(sent.uri().getPath().equals("/api/admin/eval/refund-outbox"), sent.uri().toString());
        assertTrue(sent.uri().getQuery().contains("orderNo=90002"), sent.uri().toString());
        assertEquals("T002", sent.headers().firstValue("X-Tenant-Id").orElse(null));
        assertEquals("internal-token", sent.headers().firstValue("X-Internal-Token").orElse(null));
    }

    @Test
    @DisplayName("F2：audit 代理把已验签租户透传给下游，下游按租户过滤")
    void auditForwardsVerifiedTenant() throws Exception {
        TenantContext.set(new TenantContext.Identity(
                "T002", "C001", "conv-1", UserRole.AGENT, "A2", "agent"));

        ResponseEntity<String> response = controller.audit("summary.delete", "conv-1", 20);

        assertEquals(200, response.getStatusCode().value());
        ArgumentCaptor<HttpRequest> captor = ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(captor.capture(), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
        HttpRequest sent = captor.getValue();
        assertEquals("/api/audit", sent.uri().getPath());
        assertEquals("T002", sent.headers().firstValue("X-Tenant-Id").orElse(null));
    }

    @Test
    @DisplayName("F2：买家身份不能调用 eval 代理（即使拿到了平台守卫放行）")
    void buyerCannotCallEvalProxy() throws Exception {
        TenantContext.set(new TenantContext.Identity(
                "T001", "C001", "conv-1", UserRole.BUYER, null, null));

        ResponseEntity<String> response = controller.refundOutbox(null);

        assertEquals(403, response.getStatusCode().value());
        verify(http, never()).send(any(HttpRequest.class),
                org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any());
    }

    @Test
    @DisplayName("F2：eval reset 代理不把调用方租户当查询参数，操作仍走平台守卫")
    void resetStillRequiresStaffIdentity() {
        TenantContext.set(new TenantContext.Identity(
                "T001", "C001", "conv-1", UserRole.BUYER, null, null));
        assertEquals(403, controller.reset().getStatusCode().value());

        TenantContext.set(new TenantContext.Identity(
                "T001", "C001", "conv-1", UserRole.ADMIN, "A0", "admin"));
        assertEquals(200, controller.reset().getStatusCode().value());
    }

    private MockHttpServletRequest request(String path, String opsToken) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setRequestURI(path);
        if (opsToken != null) {
            request.addHeader("X-Ops-Token", opsToken);
        }
        return request;
    }
}

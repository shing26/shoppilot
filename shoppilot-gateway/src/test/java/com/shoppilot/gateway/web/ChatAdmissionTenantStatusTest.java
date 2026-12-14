package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.feedback.FeedbackService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ratelimit.RateLimitService;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantView;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Optional;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B15-SP / ADR 0093 / AC5、AC7：生产装配（5 参）的准入先查租户目录——
 * ACTIVE 放行；DRAFT/DISABLED 拒绝 tenant.not_active；不可达 → 503 tenant.catalog.unavailable。
 * 目录拒绝时绝不建会话/工单（rateLimit 与 fallbackService 零调用）。
 */
class ChatAdmissionTenantStatusTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CacheService cache = mock(CacheService.class);
    private final RateLimitService rateLimit = mock(RateLimitService.class);
    private final FallbackService fallback = mock(FallbackService.class);
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);
    private final AgentStateMachine agent = mock(AgentStateMachine.class);

    private ChatAdmission admission() {
        return new ChatAdmission(cache, rateLimit, fallback, new SimpleMeterRegistry(), catalog);
    }

    /** 真实经过被测控制器（不 mock 控制器），只把它的下游 Agent 编排换成 mock。 */
    private MockMvc mvc() {
        ChatController controller = new ChatController(agent, JSON, new SimpleMeterRegistry(), new PromptCatalog(),
                mock(FeedbackService.class), admission());
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private MockHttpServletRequest postRequest() {
        return new MockHttpServletRequest("POST", "/api/v1/support/chat");
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("ACTIVE 租户：目录放行，进入限流判定")
    void activeTenantAllowed() {
        when(catalog.active("T001")).thenReturn(Optional.of(tenant("ACTIVE")));
        when(rateLimit.tryAcquire(anyString(), anyString(), anyString())).thenReturn(RateLimitService.Decision.pass());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv", UserRole.BUYER, null));

        ChatAdmission.Guard guard = admission().check(request(), "查询");

        assertThat(guard.catalogRejected()).isFalse();
        assertThat(guard.allowed()).isTrue();
        verify(rateLimit).tryAcquire(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("DRAFT 租户：tenant.not_active，不建会话/工单")
    void draftTenantRejected() {
        when(catalog.active("T900")).thenReturn(Optional.empty());
        TenantContext.set(new TenantContext.Identity("T900", "C001", "conv", UserRole.BUYER, null));

        ChatAdmission.Guard guard = admission().check(request(), "查询");

        assertThat(guard.catalogRejected()).isTrue();
        assertThat(guard.catalogRejection()).isEqualTo("tenant.not_active");
        assertThat(guard.allowed()).isFalse();
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
        verify(fallback, never()).escalateRateLimited(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("DISABLED 租户：tenant.not_active，不建会话/工单")
    void disabledTenantRejected() {
        when(catalog.active("T001")).thenReturn(Optional.empty());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv", UserRole.BUYER, null));

        ChatAdmission.Guard guard = admission().check(request(), "查询");

        assertThat(guard.catalogRejection()).isEqualTo("tenant.not_active");
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("目录不可达：tenant.catalog.unavailable，不建会话/工单（fail-closed）")
    void catalogUnavailableRejected() {
        when(catalog.active("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv", UserRole.BUYER, null));

        ChatAdmission.Guard guard = admission().check(request(), "查询");

        assertThat(guard.catalogRejection()).isEqualTo("tenant.catalog.unavailable");
        assertThat(guard.allowed()).isFalse();
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
        verify(fallback, never()).escalateRateLimited(anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("旧 4 参构造器：catalog=null 保持旧行为（不查目录）")
    void legacyConstructorSkipsCatalogCheck() {
        ChatAdmission legacy = new ChatAdmission(cache, rateLimit, fallback, new SimpleMeterRegistry());
        when(rateLimit.tryAcquire(anyString(), anyString(), anyString())).thenReturn(RateLimitService.Decision.pass());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv", UserRole.BUYER, null));

        ChatAdmission.Guard guard = legacy.check(request(), "查询");

        assertThat(guard.catalogRejected()).isFalse();
        assertThat(guard.allowed()).isTrue();
        verify(catalog, never()).active(anyString());
    }

    @Test
    @DisplayName("HTTP：目录不可达 → POST /chat 503 + tenant.catalog.unavailable，且不建会话/工单")
    void httpCatalogUnavailableIs503WithReasonCode() throws Exception {
        when(catalog.active("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-http", UserRole.BUYER, null));

        MvcResult result = mvc().perform(post("/api/v1/support/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"你好\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("code").asText()).isEqualTo("tenant.catalog.unavailable");
        assertThat(body.path("message").asText()).isNotBlank();
        // 503 不带 Retry-After：它不是「稍后重试」的限流信号
        assertThat(result.getResponse().getHeader("Retry-After")).isNull();
        // 不建会话/工单：限流与降级落单都没被调用，Agent 编排也没启动
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
        verify(fallback, never()).escalateRateLimited(anyString(), anyString(), anyString());
        verify(agent, never()).run(any(), any(), any());
    }

    @Test
    @DisplayName("HTTP 对照：纯限流仍为 429 + Retry-After，不变成 503")
    void httpRateLimitedStays429() throws Exception {
        when(catalog.active("T001")).thenReturn(Optional.of(tenant("ACTIVE")));
        when(rateLimit.tryAcquire(anyString(), anyString(), anyString()))
                .thenReturn(new RateLimitService.Decision(false, 1500, "tenant"));
        when(fallback.escalateRateLimited(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-http", UserRole.BUYER, null));

        MvcResult result = mvc().perform(post("/api/v1/support/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"你好\"}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(429);
        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(result.getResponse().getContentAsString()).isEmpty();
        verify(agent, never()).run(any(), any(), any());
    }

    @Test
    @DisplayName("SSE：目录不可达不抛 NPE（decision==null 不被取用），不建会话/工单")
    void streamCatalogUnavailableDoesNotNpe() {
        when(catalog.active("T001")).thenThrow(new TenantCatalogClient.Unavailable());
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-stream", UserRole.BUYER, null));
        ChatController controller = new ChatController(agent, JSON, new SimpleMeterRegistry(), new PromptCatalog(),
                mock(FeedbackService.class), admission());
        MockHttpServletResponse response = new MockHttpServletResponse();

        SseEmitter emitter = controller.stream(new ChatController.ChatRequest("你好", null),
                postRequest(), response);

        assertThat(emitter).isNotNull();
        assertThat(response.getStatus()).isEqualTo(503);
        verify(rateLimit, never()).tryAcquire(anyString(), anyString(), anyString());
        verify(fallback, never()).escalateRateLimited(anyString(), anyString(), anyString());
        verify(agent, never()).run(any(), any(), any());
    }

    private TenantView tenant(String status) {
        return new TenantView("T001", "店", "ECOMMERCE", status, 50, "主营", "保障");
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/support/chat");
        request.setRemoteAddr("127.0.0.1");
        return request;
    }
}

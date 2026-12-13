package com.shoppilot.gateway.web;

import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.agent.FallbackService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ratelimit.RateLimitService;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.tenant.TenantView;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;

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

    private final CacheService cache = mock(CacheService.class);
    private final RateLimitService rateLimit = mock(RateLimitService.class);
    private final FallbackService fallback = mock(FallbackService.class);
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);

    private ChatAdmission admission() {
        return new ChatAdmission(cache, rateLimit, fallback, new SimpleMeterRegistry(), catalog);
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

    private TenantView tenant(String status) {
        return new TenantView("T001", "店", "ECOMMERCE", status, 50, "主营", "保障");
    }

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/support/chat");
        request.setRemoteAddr("127.0.0.1");
        return request;
    }
}

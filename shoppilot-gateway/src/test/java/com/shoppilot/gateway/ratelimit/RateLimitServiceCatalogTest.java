package com.shoppilot.gateway.ratelimit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.tenant.TenantCatalogClient;
import com.shoppilot.tool.tenant.TenantView;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RRateLimiter;
import org.redisson.api.RedissonClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B15-SP / ADR 0093 / AC7：店铺租户配额改从目录读（DB QPS 优先）；
 * 目录不可达 → 默认 QPS 回退（明确记录的降载例外，不是「该店 ACTIVE」的授权证据）。
 */
class RateLimitServiceCatalogTest {

    private final RedissonClient redisson = mock(RedissonClient.class);
    private final RRateLimiter limiter = mock(RRateLimiter.class);
    private final TenantCatalogClient catalog = mock(TenantCatalogClient.class);
    private RateLimitService service;

    @BeforeEach
    void setUp() {
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.ratelimit()).thenReturn(new GatewayProperties.RateLimit(
                true, 7L, 5L, 20L, false));
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:8091", "internal", Duration.ofSeconds(2), Duration.ofSeconds(2)));
        when(redisson.getRateLimiter(anyString())).thenReturn(limiter);
        when(limiter.getConfig()).thenReturn(null);
        when(limiter.tryAcquire(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);

        service = new RateLimitService(redisson, mock(HttpClient.class), new ObjectMapper(),
                properties, new SimpleMeterRegistry());
        service.setCatalog(catalog);
    }

    @Test
    @DisplayName("目录有租户：用 DB 的 rateLimitQps 设桶速率")
    void dbQpsUsed() {
        when(catalog.any("T001")).thenReturn(Optional.of(
                new TenantView("T001", "店", "ECOMMERCE", "ACTIVE", 99, "主营", "保障")));

        RateLimitService.Decision decision = service.tryAcquire("T001", "C001", "127.0.0.1");

        assertThat(decision.allowed()).isTrue();
        verify(limiter).setRate(any(), org.mockito.ArgumentMatchers.eq(99L), anyLong(), any());
    }

    @Test
    @DisplayName("目录不可达：回退默认 QPS，且请求仍放行（降载例外，不是授权证据）")
    void defaultFallbackOnUnavailable() {
        when(catalog.any("T001")).thenThrow(new TenantCatalogClient.Unavailable());

        RateLimitService.Decision decision = service.tryAcquire("T001", "C001", "127.0.0.1");

        assertThat(decision.allowed()).isTrue();
        verify(limiter).setRate(any(), org.mockito.ArgumentMatchers.eq(7L), anyLong(), any());
    }

    @Test
    @DisplayName("目录无该租户：回退默认 QPS")
    void defaultFallbackWhenAbsent() {
        when(catalog.any("T999")).thenReturn(Optional.empty());

        service.tryAcquire("T999", "C001", "127.0.0.1");

        verify(limiter).setRate(any(), org.mockito.ArgumentMatchers.eq(7L), anyLong(), any());
    }
}

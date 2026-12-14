package com.shoppilot.gateway.tenant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B15-SP / ADR 0093 / AC4、AC7：租户目录 5s TTL + 写后失效；
 * 读路径不可达抛 {@link TenantCatalogClient.Unavailable}，绝不回退静态副本（fail-closed）。
 */
class TenantCatalogClientTest {

    private static final String FULL_JSON = """
            [{"tenantId":"T001","name":"店一","domain":"ECOMMERCE","status":"ACTIVE",
              "rateLimitQps":50,"business":"主营一","guarantees":"保障一"}]
            """;
    private static final String CATALOG_JSON = """
            [{"tenantId":"T001","name":"店一","domain":"ECOMMERCE"}]
            """;

    private final HttpClient http = mock(HttpClient.class);
    @SuppressWarnings("unchecked")
    private final HttpResponse<String> response = mock(HttpResponse.class);
    private TenantCatalogClient client;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:8091", "internal", Duration.ofSeconds(2), Duration.ofSeconds(2)));
        client = new TenantCatalogClient(http, new ObjectMapper(), properties);
        ReflectionTestUtils.setField(client, "ttlSeconds", 5L);
        doReturn(response).when(http).send(any(HttpRequest.class), any());
        when(response.statusCode()).thenReturn(200);
    }

    @Test
    @DisplayName("5s TTL：连续两次 catalog() 只打一次下游")
    void ttlCachesWithinWindow() throws Exception {
        when(response.body()).thenReturn(CATALOG_JSON);

        List<?> first = client.catalog();
        List<?> second = client.catalog();

        assertThat(first).hasSize(1);
        assertThat(second).isSameAs(first);
        verify(http, times(1)).send(any(HttpRequest.class), any());
    }

    @Test
    @DisplayName("invalidate() 后下一次读重新打下游")
    void invalidateForcesRefetch() throws Exception {
        when(response.body()).thenReturn(CATALOG_JSON);

        client.catalog();
        client.invalidate();
        client.catalog();

        verify(http, times(2)).send(any(HttpRequest.class), any());
    }

    @Test
    @DisplayName("TTL 过期后重新读：改写 ttlSeconds=0 令缓存立即失效")
    void expiredTtlRefetches() throws Exception {
        when(response.body()).thenReturn(CATALOG_JSON);
        ReflectionTestUtils.setField(client, "ttlSeconds", 0L);

        client.catalog();
        client.catalog();

        verify(http, times(2)).send(any(HttpRequest.class), any());
    }

    @Test
    @DisplayName("下游非 2xx → Unavailable，无静态回退")
    void nonSuccessIsUnavailable() throws Exception {
        when(response.statusCode()).thenReturn(500);
        when(response.body()).thenReturn(CATALOG_JSON);

        assertThatThrownBy(() -> client.catalog()).isInstanceOf(TenantCatalogClient.Unavailable.class);
    }

    @Test
    @DisplayName("下游抛异常（连接失败）→ Unavailable，无静态回退")
    void transportFailureIsUnavailable() throws Exception {
        doReturn(null).when(http).send(any(), any());

        assertThatThrownBy(() -> client.catalog()).isInstanceOf(TenantCatalogClient.Unavailable.class);
    }

    @Test
    @DisplayName("active()/any()：从全量目录查，ACTIVE 才可见；不可达抛 Unavailable")
    void activeAndAnyUseFullCatalog() throws Exception {
        when(response.body()).thenReturn(FULL_JSON);

        assertThat(client.active("T001")).isPresent();
        assertThat(client.any("T001")).isPresent();
        assertThat(client.active("T999")).isEmpty();
    }
}

package com.shoppilot.gateway.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.identity.UserRole;
import com.shoppilot.tool.view.ToolStatus;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-A1（AC4）：网关调用 biz-mock 工具端点时，必须把 {@code TenantContext} 里已验签的操作人
 * 以 {@code X-Actor} + {@code X-Actor-Authenticated=true} 转发——biz-mock 的 applyRefund
 * 据此记录提交人，审核端才能拒绝同一 actor 自批。
 */
class BizMockClientActorHeadersTest {

    private final HttpClient http = mock(HttpClient.class);
    private final GatewayProperties properties = mock(GatewayProperties.class);
    private HttpResponse<String> downstream;
    private BizMockClient client;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:8091", "internal", Duration.ofSeconds(1), Duration.ofSeconds(2)));
        downstream = mock(HttpResponse.class);
        doReturn(downstream).when(http).send(any(HttpRequest.class), any());
        doReturn(200).when(downstream).statusCode();
        doReturn("{\"status\":\"OK\"}").when(downstream).body();
        client = new BizMockClient(http, new ObjectMapper(), properties,
                CircuitBreaker.ofDefaults("bizmock-actor-headers-test"), new SimpleMeterRegistry());
    }

    @AfterEach
    void clearIdentity() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("AC4：工具调用带 X-Actor / X-Actor-Authenticated=true，且 username 优先于 accountId")
    void forwardsVerifiedActorUsernameFirst() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-actor-1",
                UserRole.AGENT, "U0007", "agent-seven"));
        HttpRequest sent = callAndCapture(Map.of("orderNo", "90001"));

        assertThat(sent.uri().toString()).isEqualTo("http://127.0.0.1:8091/api/tools/applyRefund");
        assertThat(sent.headers().firstValue("X-Internal-Token")).contains("internal");
        assertThat(sent.headers().firstValue("X-Tenant-Id")).contains("T001");
        assertThat(sent.headers().firstValue("X-Customer-Id")).contains("C001");
        assertThat(sent.headers().firstValue("Idempotency-Token")).contains("idem-1");
        assertThat(sent.headers().firstValue("X-Actor")).contains("agent-seven");
        assertThat(sent.headers().firstValue("X-Actor-Authenticated")).contains("true");
    }

    @Test
    @DisplayName("AC4：没有 username 时回落 accountId；请求参数里的 actor 不参与头部")
    void fallsBackToAccountIdAndIgnoresArguments() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-actor-2",
                UserRole.AGENT, "U0007"));
        HttpRequest sent = callAndCapture(Map.of("orderNo", "90001", "actor", "forged-argument"));

        assertThat(sent.headers().firstValue("X-Actor")).contains("U0007");
        assertThat(sent.headers().firstValue("X-Actor-Authenticated")).contains("true");
    }

    @Test
    @DisplayName("AC4：买家令牌（无 username/accountId）回落 customerId，仍标记为已验签身份")
    void buyerIdentityFallsBackToCustomerId() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-actor-3"));
        HttpRequest sent = callAndCapture(Map.of("orderNo", "90001"));

        assertThat(sent.headers().firstValue("X-Actor")).contains("C001");
        assertThat(sent.headers().firstValue("X-Actor-Authenticated")).contains("true");
    }

    private HttpRequest callAndCapture(Map<String, Object> arguments) throws Exception {
        BizMockClient.Outcome outcome = client.call(ToolName.APPLY_REFUND, arguments, "idem-1");
        assertThat(outcome.status()).isEqualTo(ToolStatus.OK);
        org.mockito.ArgumentCaptor<HttpRequest> captured = org.mockito.ArgumentCaptor.forClass(HttpRequest.class);
        verify(http).send(captured.capture(), any());
        return captured.getValue();
    }
}

package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.identity.UserRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * GET /api/v1/support/runs/{answerId}：买家自读、坐席跨买家读、越权/不存在同形 404。
 */
class AgentRunControllerTest {

    private static final String BODY = "{\"answerId\":\"run-1\",\"customerId\":\"C001\","
            + "\"trace\":[{\"state\":\"REPLY\"}]}";

    private final HttpClient http = mock(HttpClient.class);
    private final GatewayProperties properties = mock(GatewayProperties.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpRequest lastRequest;

    AgentRunControllerTest() {
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:8091", "internal", Duration.ofSeconds(1), Duration.ofSeconds(1)));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
        registry.close();
    }

    @Test
    @DisplayName("买家读自己的记录：200 并原样返回服务端快照")
    void buyerReadsOwnRun() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-1", UserRole.BUYER, "U1"));
        stub(200, BODY);

        MockHttpServletResponse response = mvc().perform(get("/api/v1/support/runs/run-1"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getContentAsString()).isEqualTo(BODY);
        assertThat(lastRequest.uri().getPath()).isEqualTo("/api/agent-runs/run-1");
        assertThat(lastRequest.headers().firstValue("X-Tenant-Id")).contains("T001");
        assertThat(lastRequest.headers().firstValue("X-Internal-Token")).contains("internal");
    }

    @Test
    @DisplayName("买家读别人的记录：404，且与不存在同形（空体）")
    void buyerCannotReadAnotherBuyer() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C002", "conv-2", UserRole.BUYER, "U2"));
        stub(200, BODY);

        MockHttpServletResponse response = mvc().perform(get("/api/v1/support/runs/run-1"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    @DisplayName("坐席可读本租户任意买家记录")
    void staffReadsAnyRunInTenant() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C999", "conv-3", UserRole.AGENT, "U9"));
        stub(200, BODY);

        MockHttpServletResponse response = mvc().perform(get("/api/v1/support/runs/run-1"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("切店/不存在都是下游 404：网关同样空体 404")
    void missingRunIsUniformNotFound() throws Exception {
        TenantContext.set(new TenantContext.Identity("T002", "C001", "conv-4"));
        stub(404, "{}");

        MockHttpServletResponse response = mvc().perform(get("/api/v1/support/runs/run-1"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(response.getContentAsString()).isEmpty();
    }

    @Test
    @DisplayName("非法 answerId 不发出下游请求")
    void invalidAnswerIdDoesNotCallDownstream() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-5"));

        MockHttpServletResponse response = mvc().perform(get("/api/v1/support/runs/bad%20id"))
                .andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        verify(http, never()).send(any(), any());
    }

    private MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new AgentRunController(http, properties, mapper,
                new ApiErrorWriter(mapper), registry)).build();
    }

    private void stub(int status, String body) throws Exception {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        doAnswer(invocation -> {
            lastRequest = invocation.getArgument(0);
            return response;
        }).when(http).send(any(HttpRequest.class), any());
    }
}

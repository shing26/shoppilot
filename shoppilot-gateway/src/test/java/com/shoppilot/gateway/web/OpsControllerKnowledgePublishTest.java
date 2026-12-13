package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.config.DevDefaultsPolicy;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.config.TenantDomainRegistry;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.HybridRetriever;
import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import com.shoppilot.gateway.llm.LlmFaultInjector;
import com.shoppilot.gateway.llm.TokenBudget;
import com.shoppilot.tool.identity.UserRole;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092 / AC5：发布与重试的鉴权矩阵、409 透传、编排失败口径。
 *
 * <p>发布 = 状态翻转（biz-mock）+ 网关编排两段；这里只钉网关段：
 * ① AGENT / ADMIN 2xx，买家 403，X-Ops-Token 沿用双准入线；
 * ② biz-mock 409（EFFECTIVE / PENDING 重复发布）原样透传且**不进入编排**（不产生第二次 bump）；
 * ③ 编排失败返回 502，行已由编排服务落 FAILED。
 */
class OpsControllerKnowledgePublishTest {

    private static final String OPS_TOKEN = "unit-ops-token";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PATH = "/api/v1/support/ops/knowledge/revisions/KR-1";

    private final ApiErrorWriter writer = new ApiErrorWriter(JSON);
    private final GatewayProperties properties = mock(GatewayProperties.class);
    private final HttpClient http = mock(HttpClient.class);
    private final KnowledgePublishService publishService = mock(KnowledgePublishService.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private HttpResponse<String> downstream;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(true, OPS_TOKEN));
        when(properties.bizmock()).thenReturn(new GatewayProperties.BizMock(
                "http://127.0.0.1:8091", "internal", Duration.ofSeconds(2), Duration.ofSeconds(2)));
        downstream = mock(HttpResponse.class);
        doReturn(downstream).when(http).send(any(HttpRequest.class), any());
        doReturn(200).when(downstream).statusCode();
        doReturn("{}").when(downstream).body();
    }

    @AfterEach
    void clearIdentity() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("AGENT：发布成功返回 EFFECTIVE 结果，编排只被调用一次")
    void agentPublishesAndGetsEffectiveOutcome() throws Exception {
        identity(UserRole.AGENT);
        when(publishService.publish("KR-1")).thenReturn(
                new KnowledgePublishService.Outcome(true, "KR-1", 5L, 5L, List.of("rule-1"), null));

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"publishState\":\"EFFECTIVE\"");
        assertThat(body).contains("\"targetEpoch\":5");
        verify(publishService).publish("KR-1");
        assertThat(registry.get("shoppilot_knowledge_revisions_total").tag("result", "published")
                .counter().count()).isEqualTo(1.0);
        assertThat(registry.get("shoppilot_knowledge_revisions_total").tag("result", "effective")
                .counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("ADMIN：发布同样 2xx（知识路径不在管理员专属名单里）")
    void adminPublishes() throws Exception {
        identity(UserRole.ADMIN);
        when(publishService.publish("KR-1")).thenReturn(
                new KnowledgePublishService.Outcome(true, "KR-1", 6L, 6L, List.of("rule-1"), null));

        assertThat(mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish"))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("BUYER：无运维凭证 → 403 role.denied，请求与编排都没发生")
    void buyerIsDeniedBeforeAnyDownstreamCall() throws Exception {
        identity(UserRole.BUYER);

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("role.denied");
        verify(http, never()).send(any(), any());
        verify(publishService, never()).publish(any());
    }

    @Test
    @DisplayName("X-Ops-Token：沿用双准入线，买家身份 + 有效运维凭证可发布")
    void validOpsTokenAdmitsBuyerIdentity() throws Exception {
        identity(UserRole.BUYER);
        when(publishService.publish("KR-1")).thenReturn(
                new KnowledgePublishService.Outcome(true, "KR-1", 7L, 7L, List.of("rule-1"), null));

        assertThat(mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish")
                .header("X-Ops-Token", OPS_TOKEN)).andReturn().getResponse().getStatus())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("重复发布 409：错误码原样透传，编排零调用（不产生第二次 bump）")
    void duplicatePublishPassesThroughWithoutOrchestration() throws Exception {
        identity(UserRole.AGENT);
        doReturn(409).when(downstream).statusCode();
        doReturn("{\"error\":\"revision.effective\"}").when(downstream).body();

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("revision.effective");
        verify(publishService, never()).publish(any());
        verify(publishService, never()).retry(any());
    }

    @Test
    @DisplayName("编排失败：502 downstream.unreachable，错误里带下游原因")
    void orchestrationFailureIsBadGateway() throws Exception {
        identity(UserRole.AGENT);
        when(publishService.publish("KR-1")).thenThrow(new IllegalStateException("ES 写失败（测试 seam）"));

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(PATH + "/publish")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(502);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("downstream_unreachable");
        assertThat(body).contains("ES 写失败");
    }

    @Test
    @DisplayName("重试：走 /retry 下游与 publishService.retry；非 2xx 原样透传")
    void retryUsesRetryPathAndPassesFailuresThrough() throws Exception {
        identity(UserRole.AGENT);
        when(publishService.retry("KR-1")).thenReturn(
                new KnowledgePublishService.Outcome(true, "KR-1", 8L, 8L, List.of("rule-1"), null));

        assertThat(mvc().perform(MockMvcRequestBuilders.post(PATH + "/retry"))
                .andReturn().getResponse().getStatus()).isEqualTo(200);
        verify(publishService).retry("KR-1");

        // 非 FAILED 的重试由 biz-mock 答 409，网关不进入编排。
        doReturn(409).when(downstream).statusCode();
        doReturn("").when(downstream).body();
        assertThat(mvc().perform(MockMvcRequestBuilders.post(PATH + "/retry"))
                .andReturn().getResponse().getStatus()).isEqualTo(409);
        verify(publishService, org.mockito.Mockito.times(1)).retry("KR-1");
    }

    private void identity(UserRole role) {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-1", role, "U-1"));
    }

    private MockMvc mvc() {
        OpsController controller = new OpsController(http, properties, mock(BizMockClient.class), JSON,
                mock(LlmFaultInjector.class), mock(CacheService.class), mock(KbEpoch.class),
                mock(TokenBudget.class), mock(HybridRetriever.class), publishService,
                mock(TenantDomainRegistry.class), mock(DevDefaultsPolicy.class), writer, registry);
        return MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new OpsAuthorizationInterceptor(properties, writer))
                .build();
    }
}

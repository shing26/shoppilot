package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.aftercare.AftercareProposalService;
import com.shoppilot.gateway.identity.AuthFilter;
import com.shoppilot.gateway.identity.JwtService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmException;
import com.shoppilot.tool.view.RefundProposalView;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** B23：独立端点鉴权、缺 customerId 拒绝、客户端自报身份无效与 LLM 失败错误信封。 */
class AftercareProposalControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "01234567890123456789012345678901";

    private AftercareProposalService service;
    private ApiErrorWriter writer;
    private JwtService jwt;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(AftercareProposalService.class);
        writer = new ApiErrorWriter(JSON);
        jwt = new JwtService(SECRET);
        mvc = MockMvcBuilders.standaloneSetup(new AftercareProposalController(service, writer))
                .addFilters(new AuthFilter(jwt, writer))
                .setControllerAdvice(new GatewayErrorHandler(writer))
                .build();
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("无 Bearer：401，服务不被调用")
    void missingBearerIsUnauthorized() throws Exception {
        mvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"订单 90001 申请退款\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        verify(service, never()).createProposal(any());
    }

    @Test
    @DisplayName("缺 customerId 的令牌：403，不继承坐席整店回退，服务不被调用")
    void tokenWithoutCustomerIdIsForbidden() throws Exception {
        JwtService staffJwt = mock(JwtService.class);
        when(staffJwt.verify(any(), any())).thenReturn(Optional.of(
                new TenantContext.Identity("T001", null, "conv-staff")));
        MockMvc staffMvc = MockMvcBuilders.standaloneSetup(new AftercareProposalController(service, writer))
                .addFilters(new AuthFilter(staffJwt, writer))
                .setControllerAdvice(new GatewayErrorHandler(writer))
                .build();

        staffMvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .header("Authorization", "Bearer staff-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"订单 90001 申请退款\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("role.denied"));

        verify(service, never()).createProposal(any());
    }

    @Test
    @DisplayName("有效买家令牌：身份只取令牌，body/query/header 自报 tenantId/customerId 不生效")
    void clientSuppliedIdentityIsIgnored() throws Exception {
        RefundProposalView proposal = new RefundProposalView(true, 19900L, "买家主观原因", true,
                "如需退款，请通过订单售后入口提交退款申请，由人工审核后由支付渠道处理。",
                "refund-eligibility-v1",
                "本结果仅为只读退款提案，不会提交退款申请；实际退款需人工审核，到账由支付渠道处理。");
        when(service.createProposal(any())).thenAnswer(invocation -> {
            TenantContext.Identity identity = TenantContext.current();
            assertThat(identity.tenantId()).isEqualTo("T001");
            assertThat(identity.customerId()).isEqualTo("C155");
            return new AftercareProposalService.ProposalResponse("PROPOSED", false, null,
                    List.of(new AftercareProposalService.Step(1, "queryOrderDetail", "正在查询订单 90001 的状态...",
                            "OK", false, false, List.of())),
                    List.of(new AftercareProposalService.ToolResult(1, "queryOrderDetail", "OK",
                            JSON.createObjectNode().put("status", "OK"))),
                    proposal, List.of(), "已生成只读退款提案，实际退款仍需人工审核，到账由支付渠道处理。", 0, 3);
        });
        ArgumentCaptor<AftercareProposalService.ProposalRequest> requestCaptor =
                ArgumentCaptor.forClass(AftercareProposalService.ProposalRequest.class);

        mvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .header("Authorization", "Bearer " + jwt.issue("T001", "C155"))
                        .header("X-Tenant-Id", "T002")
                        .header("X-Customer-Id", "C200")
                        .queryParam("tenantId", "T002")
                        .queryParam("customerId", "C200")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"query":"订单 90001 申请退款","tenantId":"T002","customerId":"C200",
                                 "operatorId":"op-evil"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("PROPOSED"))
                .andExpect(jsonPath("$.degraded").value(false))
                .andExpect(jsonPath("$.steps[0].status").value("OK"))
                .andExpect(jsonPath("$.toolResults[0].status").value("OK"))
                .andExpect(jsonPath("$.proposal.requiresHumanApproval").value(true))
                .andExpect(jsonPath("$.proposal.amountFen").value(19900));

        verify(service).createProposal(requestCaptor.capture());
        assertThat(requestCaptor.getValue().query()).isEqualTo("订单 90001 申请退款");
    }

    @Test
    @DisplayName("入参校验：空 query 返回 400 validation_failed，不调用服务")
    void blankQueryIsValidationFailure() throws Exception {
        mvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .header("Authorization", "Bearer " + jwt.issue("T001", "C155"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_failed"));

        verify(service, never()).createProposal(any());
    }

    @Test
    @DisplayName("LLM 超时/不可用：503 + ADR 0028 错误信封，不返回提案")
    void llmFailureMapsToStructuredErrorEnvelope() throws Exception {
        when(service.createProposal(any())).thenThrow(LlmException.timeout("timeout", null));

        mvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .header("Authorization", "Bearer " + jwt.issue("T001", "C155"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"订单 90001 申请退款\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("downstream_unreachable"))
                .andExpect(jsonPath("$.message").value("模型服务暂时不可用，未生成退款提案，请稍后重试"));
    }

    @Test
    @DisplayName("业务降级响应原样 200 返回 degraded=true，不伪装成功提案")
    void degradedResponseIsPassedThroughStructured() throws Exception {
        when(service.createProposal(any())).thenReturn(new AftercareProposalService.ProposalResponse(
                "DEGRADED", true, "UNAVAILABLE", List.of(), List.of(), null, List.of(),
                "业务系统暂时不可用，未生成退款提案，请稍后重试。", 0, 1));

        mvc.perform(post("/api/v1/support/aftercare/refund-proposals")
                        .header("Authorization", "Bearer " + jwt.issue("T001", "C155"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"订单 90001 申请退款\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("DEGRADED"))
                .andExpect(jsonPath("$.degraded").value(true))
                .andExpect(jsonPath("$.degradedReason").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.proposal").doesNotExist());
    }
}

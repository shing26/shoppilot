package com.shoppilot.gateway.aftercare;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.agent.IdempotencyService;
import com.shoppilot.gateway.agent.ToolDispatcher;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmException;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.view.RefundProposalView;
import com.shoppilot.tool.view.ToolStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B23 aftercare 编排 JVM 测试：真实 ToolDispatcher，只在模型与 biz-mock HTTP 边界放确定性替身。
 * 所有用例均 0 token、零真实模型调用。
 */
class AftercareProposalFlowTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger CALL_SEQ = new AtomicInteger();

    private SimpleMeterRegistry registry;
    private LlmGateway llm;
    private BizMockClient bizMock;
    private AftercareProposalService service;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        llm = mock(LlmGateway.class);
        bizMock = mock(BizMockClient.class);
        RequestTrace.start();
        TenantContext.Identity identity = new TenantContext.Identity("T001", "C155", "conv-aftercare");
        RequestTrace.bind(identity);
        TenantContext.set(identity);
        ToolDispatcher dispatcher = new ToolDispatcher(bizMock, mock(IdempotencyService.class), registry);
        service = new AftercareProposalService(llm, dispatcher, registry, JSON, 4, 0.2d);
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        RequestTrace.clear();
        registry.close();
    }

    @Test
    @DisplayName("成功三段链：真实 ToolDispatcher 依次派发 query → eligibility → proposal，响应无 PII")
    void fullReadOnlyChainProducesProposalAndSanitizesPii() throws Exception {
        when(llm.complete(any())).thenReturn(
                toolReply("queryOrderDetail", Map.of("orderNo", "90001", "tenantId", "T002", "amountFen", 1)),
                toolReply("checkRefundEligibility", Map.of("orderNo", "90001")),
                toolReply("proposeRefund", Map.of("orderNo", "90001")));
        when(bizMock.call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, QUERY_OK, false));
        when(bizMock.call(eq(ToolName.CHECK_REFUND_ELIGIBILITY), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, CHECK_ELIGIBLE, false));
        when(bizMock.call(eq(ToolName.PROPOSE_REFUND), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, PROPOSE_OK, false));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 想申请退款"));

        assertThat(response.outcome()).isEqualTo("PROPOSED");
        assertThat(response.degraded()).isFalse();
        assertThat(response.steps()).extracting(AftercareProposalService.Step::tool)
                .containsExactly("queryOrderDetail", "checkRefundEligibility", "proposeRefund");
        assertThat(response.steps()).extracting(AftercareProposalService.Step::status)
                .containsExactly("OK", "OK", "OK");
        assertThat(response.toolResults()).hasSize(3);
        assertThat(response.toolResults()).extracting(AftercareProposalService.ToolResult::status)
                .containsExactly("OK", "OK", "OK");
        RefundProposalView proposal = response.proposal();
        assertThat(proposal).isNotNull();
        assertThat(proposal.eligible()).isTrue();
        assertThat(proposal.amountFen()).isEqualTo(19900L);
        assertThat(proposal.requiresHumanApproval()).isTrue();
        assertThat(proposal.policyVersion()).isNotBlank();
        assertThat(proposal.disclaimer()).contains("人工审核").contains("支付渠道");
        assertThat(response.reasons()).isEmpty();
        assertThat(response.message()).contains("人工审核").contains("支付渠道");
        assertThat(response.ignoredToolCalls()).isZero();

        ArgumentCaptor<ToolName> toolCaptor = ArgumentCaptor.forClass(ToolName.class);
        ArgumentCaptor<Map<String, Object>> argsCaptor = argumentMapCaptor();
        verify(bizMock, times(3)).call(toolCaptor.capture(), argsCaptor.capture(), eq(null));
        assertThat(toolCaptor.getAllValues()).containsExactly(ToolName.QUERY_ORDER_DETAIL,
                ToolName.CHECK_REFUND_ELIGIBILITY, ToolName.PROPOSE_REFUND);
        assertThat(argsCaptor.getAllValues()).allSatisfy(args ->
                assertThat(args).containsOnlyKeys("orderNo").containsEntry("orderNo", "90001"));
        verify(bizMock, never()).call(eq(ToolName.APPLY_REFUND), anyMap(), any());

        ArgumentCaptor<LlmTypes.Request> requests = ArgumentCaptor.forClass(LlmTypes.Request.class);
        verify(llm, times(3)).complete(requests.capture());
        LlmTypes.Request first = requests.getAllValues().get(0);
        assertThat(first.tools()).hasSize(3);
        assertThat(first.tools()).allSatisfy(descriptor -> {
            @SuppressWarnings("unchecked")
            Map<String, Object> function = (Map<String, Object>) descriptor.get("function");
            assertThat(function.get("name")).isIn("queryOrderDetail", "checkRefundEligibility", "proposeRefund");
        });
        LlmTypes.Request second = requests.getAllValues().get(1);
        LlmTypes.Message toolMessage = second.messages().stream()
                .filter(message -> "tool".equals(message.role()))
                .findFirst()
                .orElseThrow();
        assertThat(toolMessage.content()).doesNotContain("13800001234", "文三路 1 号", "演示买家", "address");
        assertThat(toolMessage.content()).contains("90001", "PAID");

        String serialized = JSON.writeValueAsString(response);
        assertThat(serialized).doesNotContain("13800001234", "文三路 1 号", "演示买家",
                "receiverPhone", "detailAddress", "tenantId", "customerId");
        assertThat(serialized).contains("\"proposal\"");
    }

    @Test
    @DisplayName("资格不合格：只返回拒绝原因，无提案/金额，三段仍都是真实 dispatch 结果")
    void ineligibleFlowReturnsReasonsOnly() throws Exception {
        when(llm.complete(any())).thenReturn(
                toolReply("queryOrderDetail", Map.of("orderNo", "90003")),
                toolReply("checkRefundEligibility", Map.of("orderNo", "90003")),
                toolReply("proposeRefund", Map.of("orderNo", "90003")));
        when(bizMock.call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, QUERY_OK, false));
        when(bizMock.call(eq(ToolName.CHECK_REFUND_ELIGIBILITY), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, CHECK_INELIGIBLE, false));
        when(bizMock.call(eq(ToolName.PROPOSE_REFUND), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.STATE_NOT_ALLOWED, PROPOSE_REJECTED, false));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90003 申请退款"));

        assertThat(response.outcome()).isEqualTo("INELIGIBLE");
        assertThat(response.proposal()).isNull();
        assertThat(response.reasons()).containsExactly("已超过 7 天退款时限");
        assertThat(response.steps()).extracting(AftercareProposalService.Step::status)
                .containsExactly("OK", "OK", "STATE_NOT_ALLOWED");
        assertThat(response.toolResults()).hasSize(3);
        assertThat(response.message()).contains("不满足退款条件");
        assertThat(JSON.writeValueAsString(response)).contains("\"proposal\":null");
        verify(bizMock, never()).call(eq(ToolName.APPLY_REFUND), anyMap(), any());
    }

    @Test
    @DisplayName("跨店/不存在：三步真实 NOT_FOUND，不生成提案、不泄露归属")
    void notFoundFlowIsStructuredAndHasNoProposal() throws Exception {
        when(llm.complete(any())).thenReturn(
                toolReply("queryOrderDetail", Map.of("orderNo", "90001")),
                toolReply("checkRefundEligibility", Map.of("orderNo", "90001")),
                toolReply("proposeRefund", Map.of("orderNo", "90001")));
        for (ToolName tool : List.of(ToolName.QUERY_ORDER_DETAIL, ToolName.CHECK_REFUND_ELIGIBILITY,
                ToolName.PROPOSE_REFUND)) {
            when(bizMock.call(eq(tool), anyMap(), eq(null)))
                    .thenReturn(new BizMockClient.Outcome(ToolStatus.NOT_FOUND, notFoundJson(tool), false));
        }

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("NOT_FOUND");
        assertThat(response.proposal()).isNull();
        assertThat(response.steps()).extracting(AftercareProposalService.Step::status)
                .containsExactly("NOT_FOUND", "NOT_FOUND", "NOT_FOUND");
        assertThat(response.toolResults()).hasSize(3);
        assertThat(JSON.writeValueAsString(response))
                .doesNotContain("tenantId", "customerId", "13800001234", "文三路 1 号");
    }

    @Test
    @DisplayName("模型未发工具调用：不伪造步骤/结果/提案")
    void noToolCallProducesNoFabricatedResults() {
        when(llm.complete(any())).thenReturn(LlmTypes.Reply.text("请提供订单号"));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("我要退款"));

        assertThat(response.outcome()).isEqualTo("NO_TOOL_CALL");
        assertThat(response.steps()).isEmpty();
        assertThat(response.toolResults()).isEmpty();
        assertThat(response.proposal()).isNull();
        assertThat(response.message()).doesNotContain("queryOrderDetail", "checkRefundEligibility",
                "proposeRefund", "orderNo", "OK", "STATE_NOT_ALLOWED");
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("缺订单号：走 ToolDispatcher 缺槽追问，不发起查询")
    void missingOrderNoTriggersSlotQuestionWithoutDispatch() {
        when(llm.complete(any())).thenReturn(toolReply("queryOrderDetail", Map.of()));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("我要退款"));

        assertThat(response.outcome()).isEqualTo("SLOT_REQUIRED");
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).status()).isEqualTo("SLOT_REQUIRED");
        assertThat(response.steps().get(0).fabricated()).isFalse();
        assertThat(response.steps().get(0).missingSlots()).containsExactly("orderNo");
        assertThat(response.toolResults()).isEmpty();
        assertThat(response.proposal()).isNull();
        assertThat(response.message()).contains("订单号");
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("编造订单号：走既有 provenance 拦截，不发起查询")
    void fabricatedOrderNoIsRejectedBeforeBizMock() {
        when(llm.complete(any())).thenReturn(toolReply("queryOrderDetail", Map.of("orderNo", "10023")));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("我要退款"));

        assertThat(response.outcome()).isEqualTo("SLOT_REQUIRED");
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).fabricated()).isTrue();
        assertThat(response.steps().get(0).missingSlots()).containsExactly("orderNo");
        assertThat(response.toolResults()).isEmpty();
        assertThat(response.proposal()).isNull();
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("未知工具：走 ToolDispatcher unknown 兜底且不回显任意工具名")
    void unknownToolFallsBackWithoutDispatch() {
        when(llm.complete(any())).thenReturn(toolReply("deleteAllOrders", Map.of("orderNo", "90001")));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("UNKNOWN_TOOL");
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).tool()).isEqualTo("UNKNOWN");
        assertThat(response.steps().get(0).status()).isEqualTo("UNAVAILABLE");
        assertThat(response.toolResults()).hasSize(1);
        assertThat(response.toolResults().get(0).status()).isEqualTo("UNAVAILABLE");
        assertThat(response.proposal()).isNull();
        assertThat(response.toString()).doesNotContain("deleteAllOrders");
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("模型点名 applyRefund：协议外写工具被拒绝，绝不调用")
    void applyRefundIsNeverDispatched() {
        when(llm.complete(any())).thenReturn(toolReply("applyRefund", Map.of("orderNo", "90001")));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("TOOL_NOT_ALLOWED");
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).status()).isEqualTo("TOOL_NOT_ALLOWED");
        assertThat(response.toolResults()).isEmpty();
        assertThat(response.proposal()).isNull();
        verify(bizMock, never()).call(any(), anyMap(), any());
        verify(llm, times(1)).complete(any());
    }

    @Test
    @DisplayName("跳过前置步骤直接 proposeRefund：OUT_OF_ORDER，不发起调用、不生成提案")
    void outOfOrderProposalIsRejectedWithoutDispatch() {
        when(llm.complete(any())).thenReturn(toolReply("proposeRefund", Map.of("orderNo", "90001")));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("OUT_OF_ORDER");
        assertThat(response.proposal()).isNull();
        assertThat(response.steps().get(0).status()).isEqualTo("OUT_OF_ORDER");
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("多 tool call：只执行第一个，其余忽略且计数可见")
    void multipleToolCallsExecuteOnlyFirstAndCountVisible() {
        LlmTypes.ToolCall query = new LlmTypes.ToolCall("call-" + CALL_SEQ.incrementAndGet(),
                "queryOrderDetail", Map.of("orderNo", "90001"));
        LlmTypes.ToolCall write = new LlmTypes.ToolCall("call-" + CALL_SEQ.incrementAndGet(),
                "applyRefund", Map.of("orderNo", "90001"));
        when(llm.complete(any())).thenReturn(
                new LlmTypes.Reply("", List.of(query, write), 1, 1, null),
                LlmTypes.Reply.text("好的"));
        when(bizMock.call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, QUERY_OK, false));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("INCOMPLETE");
        assertThat(response.proposal()).isNull();
        assertThat(response.ignoredToolCalls()).isEqualTo(1);
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).tool()).isEqualTo("queryOrderDetail");
        assertThat(registry.get("shoppilot_llm_multi_tool_calls_total").counter().count()).isEqualTo(1.0d);
        verify(bizMock, times(1)).call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null));
        verify(bizMock, never()).call(eq(ToolName.APPLY_REFUND), anyMap(), any());
    }

    @Test
    @DisplayName("biz-mock 超时/熔断：结构化 degraded=true，不写成无资格或可退款")
    void degradedBizMockReturnsStructuredDegradation() {
        when(llm.complete(any())).thenReturn(toolReply("queryOrderDetail", Map.of("orderNo", "90001")));
        when(bizMock.call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.TIMEOUT,
                        "{\"tool\":\"queryOrderDetail\",\"status\":\"TIMEOUT\",\"message\":\"业务系统响应超时\"}",
                        true));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("DEGRADED");
        assertThat(response.degraded()).isTrue();
        assertThat(response.degradedReason()).isEqualTo("TIMEOUT");
        assertThat(response.proposal()).isNull();
        assertThat(response.reasons()).isEmpty();
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).status()).isEqualTo("TIMEOUT");
        assertThat(response.steps().get(0).degraded()).isTrue();
        assertThat(response.toolResults()).hasSize(1);
        assertThat(response.message()).contains("未生成退款提案")
                .doesNotContain("不满足退款条件", "可退款", "已生成");
        verify(llm, times(1)).complete(any());
        verify(bizMock, times(1)).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("模型超时/不可用：异常向上抛出，由端点映射为结构化错误信封")
    void llmFailurePropagatesWithoutFabricatingResults() {
        when(llm.complete(any())).thenThrow(LlmException.timeout("timeout", null));

        assertThatThrownBy(() -> service.createProposal(
                new AftercareProposalService.ProposalRequest("订单 90001 申请退款")))
                .isInstanceOf(LlmException.class);
        verify(bizMock, never()).call(any(), anyMap(), any());
    }

    @Test
    @DisplayName("模型只查了订单就停：INCOMPLETE，不伪造资格/提案")
    void stoppingAfterQueryIsIncomplete() {
        when(llm.complete(any())).thenReturn(
                toolReply("queryOrderDetail", Map.of("orderNo", "90001")),
                LlmTypes.Reply.text("已为您查询订单"));
        when(bizMock.call(eq(ToolName.QUERY_ORDER_DETAIL), anyMap(), eq(null)))
                .thenReturn(new BizMockClient.Outcome(ToolStatus.OK, QUERY_OK, false));

        AftercareProposalService.ProposalResponse response =
                service.createProposal(new AftercareProposalService.ProposalRequest("订单 90001 申请退款"));

        assertThat(response.outcome()).isEqualTo("INCOMPLETE");
        assertThat(response.proposal()).isNull();
        assertThat(response.steps()).hasSize(1);
        assertThat(response.steps().get(0).status()).isEqualTo("OK");
        verify(bizMock, times(1)).call(any(), anyMap(), any());
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<Map<String, Object>> argumentMapCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    private static LlmTypes.Reply toolReply(String name, Map<String, Object> arguments) {
        return new LlmTypes.Reply("", List.of(new LlmTypes.ToolCall("call-" + CALL_SEQ.incrementAndGet(),
                name, new LinkedHashMap<>(arguments))), 1, 1, null);
    }

    private static String notFoundJson(ToolName tool) {
        return "{\"tool\":\"" + tool.apiName() + "\",\"status\":\"NOT_FOUND\",\"payload\":null,"
                + "\"message\":\"未在本店找到该订单，若您在其他店铺购买请联系对应店铺客服\",\"allowedActions\":[]}";
    }

    private static final String QUERY_OK = """
            {"tool":"queryOrderDetail","status":"OK","payload":{
              "orderNo":"90001","amountFen":19900,"status":"PAID","categoryName":"生鲜果蔬",
              "serviceFlags":["FRESH_GUARANTEE"],
              "address":{"receiverName":"演示买家","receiverPhone":"13800001234","province":"浙江省",
                "city":"杭州市","district":"西湖区","detailAddress":"文三路 1 号"},
              "createdAt":"2026-12-15T00:00:00Z","paidAt":"2026-12-15T00:10:00Z",
              "shippedAt":null,"refundReview":null,"payoutBoundary":null},
              "message":null,"allowedActions":[]}
            """;

    private static final String CHECK_ELIGIBLE = """
            {"tool":"checkRefundEligibility","status":"OK","payload":{
              "eligible":true,"reasons":[],"reasonCodes":[],
              "ruleVersion":"refund-eligibility-v1",
              "ruleIds":["STATUS_REFUNDABLE","WINDOW_FROM_CREATED_AT_7D","NO_ACTIVE_REFUND",
                "AMOUNT_POSITIVE_WITHIN_PAID","DATA_FAIL_CLOSED"],
              "orderStatus":"PAID","evaluatedAt":"2026-12-17T00:00:00Z",
              "deadline":"2026-12-22T00:00:00Z","maxRefundableFen":19900,"existingRefundStatus":null},
              "message":null,"allowedActions":[]}
            """;

    private static final String CHECK_INELIGIBLE = """
            {"tool":"checkRefundEligibility","status":"OK","payload":{
              "eligible":false,"reasons":["已超过 7 天退款时限"],"reasonCodes":["WINDOW_EXPIRED"],
              "ruleVersion":"refund-eligibility-v1","ruleIds":["STATUS_REFUNDABLE","WINDOW_FROM_CREATED_AT_7D"],
              "orderStatus":"DELIVERED","evaluatedAt":"2026-12-17T00:00:00Z",
              "deadline":"2026-12-10T00:00:00Z","maxRefundableFen":null,"existingRefundStatus":null},
              "message":null,"allowedActions":[]}
            """;

    private static final String PROPOSE_OK = """
            {"tool":"proposeRefund","status":"OK","payload":{
              "eligible":true,"amountFen":19900,"reason":"买家主观原因","requiresHumanApproval":true,
              "nextAction":"如需退款，请通过订单售后入口提交退款申请，由人工审核后由支付渠道处理。",
              "policyVersion":"refund-eligibility-v1",
              "disclaimer":"本结果仅为只读退款提案，不会提交退款申请；实际退款需人工审核，到账由支付渠道处理。"},
              "message":null,"allowedActions":[]}
            """;

    private static final String PROPOSE_REJECTED = """
            {"tool":"proposeRefund","status":"STATE_NOT_ALLOWED","payload":null,
              "message":"已超过 7 天退款时限","allowedActions":["checkRefundEligibility"]}
            """;
}

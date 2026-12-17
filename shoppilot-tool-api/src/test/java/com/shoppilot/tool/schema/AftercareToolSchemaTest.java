package com.shoppilot.tool.schema;

import com.shoppilot.tool.Intent;
import com.shoppilot.tool.ToolContracts;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.ToolRiskTier;
import com.shoppilot.tool.request.CheckRefundEligibilityRequest;
import com.shoppilot.tool.request.ProposeRefundRequest;
import com.shoppilot.tool.view.RefundEligibilityView;
import com.shoppilot.tool.view.RefundProposalView;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** B23：aftercare 只读工具契约、schema、既有 chat 工具面不变与视图无 PII 字段。 */
class AftercareToolSchemaTest {

    @Test
    @DisplayName("两个新工具只读、非 HITL、非审批、不占聊天意图")
    void aftercareToolsAreReadOnlyAndOutsideChatIntents() {
        for (ToolName tool : List.of(ToolName.CHECK_REFUND_ELIGIBILITY, ToolName.PROPOSE_REFUND)) {
            assertThat(tool.riskTier()).isEqualTo(ToolRiskTier.READ_ONLY);
            assertThat(tool.requiresHitl()).isFalse();
            assertThat(tool.requiresApproval()).isFalse();
            assertThat(tool.intent()).isNull();
            assertThat(ToolName.fromApiName(tool.apiName())).isSameAs(tool);
        }
        assertThat(ToolName.CHECK_REFUND_ELIGIBILITY.apiName()).isEqualTo("checkRefundEligibility");
        assertThat(ToolName.PROPOSE_REFUND.apiName()).isEqualTo("proposeRefund");
        assertThat(ToolName.values()).hasSize(6);
        assertThat(ToolName.forIntent(null)).isNull();
        assertThat(ToolName.forIntent(Intent.ACTION_REFUND)).isEqualTo(ToolName.APPLY_REFUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("新请求 schema 由 record 组件生成：只有 orderNo 且必填、additionalProperties=false")
    void aftercareRequestSchemasComeFromRecordComponents() {
        assertThat(ToolContracts.requestType(ToolName.CHECK_REFUND_ELIGIBILITY))
                .isEqualTo(CheckRefundEligibilityRequest.class);
        assertThat(ToolContracts.requestType(ToolName.PROPOSE_REFUND))
                .isEqualTo(ProposeRefundRequest.class);

        for (Class<?> requestType : List.of(CheckRefundEligibilityRequest.class, ProposeRefundRequest.class)) {
            Map<String, Object> schema = ToolSchemaGenerator.parameterSchema(requestType);
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            assertThat(properties).containsOnlyKeys("orderNo");
            assertThat((List<String>) schema.get("required")).containsExactly("orderNo");
            assertThat(schema.get("additionalProperties")).isEqualTo(false);
            assertThat(ToolSchemaGenerator.requiredParams(requestType)).containsExactly("orderNo");
            Map<String, Object> orderNo = (Map<String, Object>) properties.get("orderNo");
            assertThat(orderNo.get("type")).isEqualTo("string");
            assertThat((String) orderNo.get("description")).doesNotContain("10023");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("chat 工具面仍只有四个动作工具；aftercare 工具面是独立的三段只读链")
    void chatActionSurfaceIsUnchangedAndAftercareDescriptorsAreSeparate() {
        List<Map<String, Object>> chat = ToolContracts.actionDescriptors();
        assertThat(chat).hasSize(4);
        assertThat(chat.stream()
                .map(descriptor -> ((Map<String, Object>) descriptor.get("function")).get("name").toString())
                .toList())
                .containsExactly("queryOrderDetail", "queryLogistics", "modifyDeliveryAddress", "applyRefund");

        List<Map<String, Object>> aftercare = ToolContracts.aftercareDescriptors();
        assertThat(aftercare).hasSize(3);
        assertThat(aftercare.stream()
                .map(descriptor -> ((Map<String, Object>) descriptor.get("function")).get("name").toString())
                .toList())
                .containsExactly("queryOrderDetail", "checkRefundEligibility", "proposeRefund");
        assertThat(aftercare).noneMatch(descriptor ->
                "applyRefund".equals(((Map<String, Object>) descriptor.get("function")).get("name")));
        assertThat(ToolContracts.AFTERCARE_TOOLS).containsExactly(
                ToolName.QUERY_ORDER_DETAIL, ToolName.CHECK_REFUND_ELIGIBILITY, ToolName.PROPOSE_REFUND);
    }

    @Test
    @DisplayName("资格/提案视图字段齐备且不含身份、手机号、地址字段")
    void viewsCarryStructuredFieldsWithoutPii() {
        Set<String> eligibilityFields = fieldsOf(RefundEligibilityView.class);
        assertThat(eligibilityFields).contains("eligible", "reasons", "reasonCodes", "ruleVersion", "ruleIds",
                "orderStatus", "evaluatedAt", "deadline", "maxRefundableFen", "existingRefundStatus");
        Set<String> proposalFields = fieldsOf(RefundProposalView.class);
        assertThat(proposalFields).contains("eligible", "amountFen", "reason", "requiresHumanApproval",
                "nextAction", "policyVersion", "disclaimer");

        Set<String> forbidden = Set.of("tenantId", "customerId", "receiverPhone", "receiverName",
                "detailAddress", "address");
        assertThat(eligibilityFields).doesNotContainAnyElementsOf(forbidden);
        assertThat(proposalFields).doesNotContainAnyElementsOf(forbidden);
    }

    private static Set<String> fieldsOf(Class<?> recordType) {
        return Arrays.stream(recordType.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
    }
}

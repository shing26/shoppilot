package com.shoppilot.tool.view;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;

/**
 * 只读退款资格视图。刻意不含 tenantId/customerId/手机号/地址等 PII；
 * 不合格时 {@code maxRefundableFen} 为 null，不返回可退金额。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RefundEligibilityView(
        boolean eligible,
        List<String> reasons,
        List<String> reasonCodes,
        String ruleVersion,
        List<String> ruleIds,
        OrderStatus orderStatus,
        Instant evaluatedAt,
        Instant deadline,
        Long maxRefundableFen,
        String existingRefundStatus) {
}

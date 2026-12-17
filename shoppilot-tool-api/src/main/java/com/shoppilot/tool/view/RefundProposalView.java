package com.shoppilot.tool.view;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 只读退款提案视图：仅表示「可向买家展示的建议」，不表示退款已提交或已受理。
 * 真正退款仍走既有 applyRefund 受理 + 人工审核 + 支付渠道到账边界。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RefundProposalView(
        boolean eligible,
        long amountFen,
        String reason,
        boolean requiresHumanApproval,
        String nextAction,
        String policyVersion,
        String disclaimer) {
}

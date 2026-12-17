package com.shoppilot.bizmock.service;

import com.shoppilot.tool.view.OrderStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 退款资格纯函数（B23 / ADR 0095）：资格工具、只读提案与 {@code applyRefund} 共用同一事实源，
 * 避免「资格说可退、applyRefund 说超窗」的两处漂移。
 *
 * <p>窗口锚点显式沿用既有 biz-mock 语义：以 {@code order.createdAt} 起算 7 天，
 * 边界保持 {@code Duration.between(createdAt, now).compareTo(Duration.ofDays(7)) > 0} 才拒绝
 * （恰好 7 天仍可退）。独立 kernel 的 {@code RefundPolicy} 用 {@code paidAt}，本仓不接 kernel，
 * 本类不静默改锚点；该分歧记录在 ADR 0095。
 *
 * <p>异常数据一律 fail-closed：缺时间戳、未知状态、金额非正、重复在办退款都返回不可退及明确原因，
 * 不抛 NPE / 不默认放行。
 */
public final class RefundEligibilityPolicy {

    public static final String RULE_VERSION = "refund-eligibility-v1";
    public static final Duration REFUND_WINDOW = Duration.ofDays(7);
    public static final List<String> RULE_IDS = List.of(
            "STATUS_REFUNDABLE",
            "WINDOW_FROM_CREATED_AT_7D",
            "NO_ACTIVE_REFUND",
            "AMOUNT_POSITIVE_WITHIN_PAID",
            "DATA_FAIL_CLOSED");

    private RefundEligibilityPolicy() {
    }

    /**
     * @param existingRefundStatus 最近一笔退款状态（PENDING_REVIEW / PROCESSING / REJECTED / null）
     * @param activeRefundCount    当前在办退款笔数；正常由唯一键保证 0/1，>1 视为异常数据
     */
    public record Input(
            OrderStatus status,
            Instant createdAt,
            Instant paidAt,
            long orderAmountFen,
            String existingRefundStatus,
            int activeRefundCount,
            Instant now) {
    }

    public record Decision(
            boolean eligible,
            List<String> reasons,
            List<String> reasonCodes,
            OrderStatus orderStatus,
            Instant evaluatedAt,
            Instant deadline,
            Long maxRefundableFen,
            String existingRefundStatus,
            String ruleVersion,
            List<String> ruleIds) {
    }

    public static Decision evaluate(Input input) {
        List<String> reasons = new ArrayList<>();
        List<String> codes = new ArrayList<>();
        if (input == null) {
            add(reasons, codes, "INPUT_MISSING", "退款资格输入缺失，无法判断");
            return decision(false, reasons, codes, null, null, null, null, null);
        }
        Instant now = input.now();
        Instant deadline = input.createdAt() == null ? null : input.createdAt().plus(REFUND_WINDOW);
        OrderStatus status = input.status();

        if (status == null) {
            add(reasons, codes, "ORDER_STATUS_UNKNOWN", "订单状态异常，无法判断退款资格");
        } else if (!status.refundable()) {
            add(reasons, codes, statusReasonCode(status), statusReason(status));
        }

        if (input.createdAt() == null) {
            add(reasons, codes, "MISSING_CREATED_AT", "订单缺少下单时间，无法判断退款时限");
        }
        if (now == null) {
            add(reasons, codes, "MISSING_EVALUATION_TIME", "缺少评估时间，无法判断退款时限");
        }

        if (status != null && status.refundable()) {
            if (input.paidAt() == null) {
                add(reasons, codes, "MISSING_PAID_AT", "订单缺少支付时间，无法判断退款资格");
            }
            if (input.createdAt() != null && now != null
                    && Duration.between(input.createdAt(), now).compareTo(REFUND_WINDOW) > 0) {
                add(reasons, codes, "WINDOW_EXPIRED", "已超过 7 天退款时限");
            }
            if (input.orderAmountFen() <= 0) {
                add(reasons, codes, "ORDER_AMOUNT_NON_POSITIVE", "订单实付金额异常，无法退款");
            }
        }

        // 在办事实以 active_order_id 唯一键为准（V9 迁移已回填 active 状态）；最近一笔退款的状态
        // 仅作展示字段。这样不会把绕过实体直接落库、active_order_id 为空的历史/测试行误判为在办。
        if (input.activeRefundCount() > 1) {
            add(reasons, codes, "DUPLICATE_ACTIVE_REFUND", "订单存在多笔在办退款，需人工核查");
        } else if (status != OrderStatus.REFUNDING && input.activeRefundCount() == 1) {
            add(reasons, codes, "ACTIVE_REFUND_EXISTS", "已存在在办退款，不能重复申请");
        }

        boolean eligible = reasons.isEmpty();
        Long maxRefundable = eligible ? input.orderAmountFen() : null;
        return decision(eligible, reasons, codes, status, now, deadline, maxRefundable,
                input.existingRefundStatus());
    }

    /**
     * 请求金额校验（与资格规则同源）：{@code null} 表示默认订单实付全额；
     * 非正数、超过实付或订单实付异常一律拒绝。返回空 Optional 表示通过。
     */
    public static java.util.Optional<String> validateRequestedAmount(Long requestedAmountFen, long orderAmountFen) {
        if (orderAmountFen <= 0) {
            return java.util.Optional.of("订单实付金额异常，无法退款");
        }
        if (requestedAmountFen == null) {
            return java.util.Optional.empty();
        }
        if (requestedAmountFen <= 0) {
            return java.util.Optional.of("退款金额必须大于 0");
        }
        if (requestedAmountFen > orderAmountFen) {
            return java.util.Optional.of("退款金额不得超过订单实付金额");
        }
        return java.util.Optional.empty();
    }

    private static Decision decision(boolean eligible, List<String> reasons, List<String> codes,
                                     OrderStatus status, Instant evaluatedAt, Instant deadline,
                                     Long maxRefundableFen, String existingRefundStatus) {
        return new Decision(eligible, List.copyOf(reasons), List.copyOf(codes), status, evaluatedAt,
                deadline, maxRefundableFen, existingRefundStatus, RULE_VERSION, RULE_IDS);
    }

    private static void add(List<String> reasons, List<String> codes, String code, String reason) {
        codes.add(code);
        reasons.add(reason);
    }

    private static String statusReasonCode(OrderStatus status) {
        return switch (status) {
            case CREATED -> "ORDER_NOT_PAID";
            case COMPLETED -> "ORDER_COMPLETED";
            case CANCELLED -> "ORDER_CANCELLED";
            case REFUNDING -> "ORDER_REFUNDING";
            case REFUNDED -> "ORDER_REFUNDED";
            default -> "ORDER_STATUS_UNKNOWN";
        };
    }

    private static String statusReason(OrderStatus status) {
        return switch (status) {
            case CREATED -> "订单尚未支付，不支持发起退款";
            case COMPLETED -> "订单已完成，不支持发起退款";
            case CANCELLED -> "订单已取消，不支持发起退款";
            case REFUNDING -> "订单退款中，已存在在办退款，不支持发起退款";
            case REFUNDED -> "订单已退款，不支持发起退款";
            default -> "订单状态异常，无法判断退款资格";
        };
    }
}

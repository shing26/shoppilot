package com.shoppilot.bizmock;

import com.shoppilot.bizmock.service.RefundEligibilityPolicy;
import com.shoppilot.tool.view.OrderStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/** B23：退款资格纯函数固定 Clock 边界矩阵（AC4）。 */
class RefundEligibilityTest {

    private static final Instant NOW = Instant.parse("2026-12-17T12:00:00Z");

    private static RefundEligibilityPolicy.Input input(OrderStatus status, Instant createdAt, Instant paidAt,
                                                       long amountFen, String existingStatus,
                                                       int activeCount, Instant now) {
        return new RefundEligibilityPolicy.Input(status, createdAt, paidAt, amountFen,
                existingStatus, activeCount, now);
    }

    private static RefundEligibilityPolicy.Decision eligibleInput(OrderStatus status) {
        Instant created = NOW.minus(Duration.ofDays(2));
        return RefundEligibilityPolicy.evaluate(input(status, created, created.plusSeconds(600),
                19900L, null, 0, NOW));
    }

    @Test
    @DisplayName("PAID / SHIPPED / DELIVERED 窗口内可退，返回全额与 7 天截止时间")
    void refundableStatusesWithinWindowAreEligible() {
        for (OrderStatus status : List.of(OrderStatus.PAID, OrderStatus.SHIPPED, OrderStatus.DELIVERED)) {
            Instant created = NOW.minus(Duration.ofDays(2));
            RefundEligibilityPolicy.Decision decision = RefundEligibilityPolicy.evaluate(
                    input(status, created, created.plusSeconds(600), 19900L, null, 0, NOW));

            assertThat(decision.eligible()).as(status.name()).isTrue();
            assertThat(decision.reasons()).isEmpty();
            assertThat(decision.reasonCodes()).isEmpty();
            assertThat(decision.maxRefundableFen()).isEqualTo(19900L);
            assertThat(decision.deadline()).isEqualTo(created.plus(RefundEligibilityPolicy.REFUND_WINDOW));
            assertThat(decision.orderStatus()).isEqualTo(status);
            assertThat(decision.evaluatedAt()).isEqualTo(NOW);
            assertThat(decision.ruleVersion()).isEqualTo(RefundEligibilityPolicy.RULE_VERSION);
            assertThat(decision.ruleIds()).isNotEmpty();
        }
    }

    @Test
    @DisplayName("非可退状态全部拒绝且原因可区分；REFUNDING 明确含在办退款/退款中")
    void nonRefundableStatusesAreRejectedWithDistinctReasons() {
        Map<OrderStatus, String> expectedCodes = Map.of(
                OrderStatus.CREATED, "ORDER_NOT_PAID",
                OrderStatus.COMPLETED, "ORDER_COMPLETED",
                OrderStatus.CANCELLED, "ORDER_CANCELLED",
                OrderStatus.REFUNDING, "ORDER_REFUNDING",
                OrderStatus.REFUNDED, "ORDER_REFUNDED");
        Instant created = NOW.minus(Duration.ofHours(2));
        Map<String, Long> reasonTexts = expectedCodes.keySet().stream()
                .map(status -> RefundEligibilityPolicy.evaluate(
                        input(status, created, created.plusSeconds(60), 19900L, null, 0, NOW)))
                .peek(decision -> {
                    assertThat(decision.eligible()).isFalse();
                    assertThat(decision.maxRefundableFen()).isNull();
                    assertThat(decision.reasons()).hasSize(1);
                })
                .map(decision -> decision.reasons().get(0))
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        assertThat(reasonTexts.values()).allMatch(count -> count == 1L);

        for (Map.Entry<OrderStatus, String> entry : expectedCodes.entrySet()) {
            RefundEligibilityPolicy.Decision decision = RefundEligibilityPolicy.evaluate(
                    input(entry.getKey(), created, created.plusSeconds(60), 19900L, null, 0, NOW));
            assertThat(decision.reasonCodes()).contains(entry.getValue());
        }
        RefundEligibilityPolicy.Decision refunding = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.REFUNDING, created, created.plusSeconds(60), 19900L,
                        "PENDING_REVIEW", 1, NOW));
        assertThat(refunding.reasons().get(0)).contains("在办退款").contains("退款中");
        assertThat(refunding.reasonCodes()).contains("ORDER_REFUNDING");
    }

    @Test
    @DisplayName("7 天边界：恰好 7 天可退，7 天 + 1 秒拒绝")
    void sevenDayBoundaryMatchesExistingApplyRefundRule() {
        Instant exact = NOW.minus(Duration.ofDays(7));
        RefundEligibilityPolicy.Decision onBoundary = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, exact, exact.plusSeconds(600), 19900L, null, 0, NOW));
        assertThat(onBoundary.eligible()).isTrue();

        Instant expired = NOW.minus(Duration.ofDays(7)).minusSeconds(1);
        RefundEligibilityPolicy.Decision pastBoundary = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, expired, expired.plusSeconds(600), 19900L, null, 0, NOW));
        assertThat(pastBoundary.eligible()).isFalse();
        assertThat(pastBoundary.reasonCodes()).containsExactly("WINDOW_EXPIRED");
        assertThat(pastBoundary.reasons()).containsExactly("已超过 7 天退款时限");
        assertThat(pastBoundary.maxRefundableFen()).isNull();
    }

    @Test
    @DisplayName("金额规则：null 默认全额；0、负数、超限拒绝；订单实付非正拒绝")
    void amountRulesRejectNonPositiveAndOverLimit() {
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(null, 19900L)).isEmpty();
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(19900L, 19900L)).isEmpty();
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(1L, 19900L)).isEmpty();

        assertThat(RefundEligibilityPolicy.validateRequestedAmount(0L, 19900L))
                .contains("退款金额必须大于 0");
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(-1L, 19900L))
                .contains("退款金额必须大于 0");
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(19901L, 19900L))
                .contains("退款金额不得超过订单实付金额");
        assertThat(RefundEligibilityPolicy.validateRequestedAmount(100L, 0L))
                .contains("订单实付金额异常，无法退款");

        Instant created = NOW.minus(Duration.ofDays(1));
        RefundEligibilityPolicy.Decision zeroOrderAmount = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(600), 0L, null, 0, NOW));
        assertThat(zeroOrderAmount.eligible()).isFalse();
        assertThat(zeroOrderAmount.reasonCodes()).contains("ORDER_AMOUNT_NON_POSITIVE");
        assertThat(zeroOrderAmount.maxRefundableFen()).isNull();
    }

    @Test
    @DisplayName("异常数据 fail-closed：缺时间、未知状态、重复在办退款、在办退款均不抛异常")
    void anomalousDataFailsClosed() {
        Instant created = NOW.minus(Duration.ofDays(1));

        RefundEligibilityPolicy.Decision nullInput = RefundEligibilityPolicy.evaluate(null);
        assertThat(nullInput.eligible()).isFalse();
        assertThat(nullInput.reasonCodes()).contains("INPUT_MISSING");

        RefundEligibilityPolicy.Decision nullStatus = RefundEligibilityPolicy.evaluate(
                input(null, created, created.plusSeconds(60), 19900L, null, 0, NOW));
        assertThat(nullStatus.eligible()).isFalse();
        assertThat(nullStatus.reasonCodes()).contains("ORDER_STATUS_UNKNOWN");

        RefundEligibilityPolicy.Decision missingCreated = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, null, created.plusSeconds(60), 19900L, null, 0, NOW));
        assertThat(missingCreated.eligible()).isFalse();
        assertThat(missingCreated.reasonCodes()).contains("MISSING_CREATED_AT");
        assertThat(missingCreated.deadline()).isNull();

        RefundEligibilityPolicy.Decision missingPaid = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, null, 19900L, null, 0, NOW));
        assertThat(missingPaid.eligible()).isFalse();
        assertThat(missingPaid.reasonCodes()).contains("MISSING_PAID_AT");

        RefundEligibilityPolicy.Decision missingNow = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L, null, 0, null));
        assertThat(missingNow.eligible()).isFalse();
        assertThat(missingNow.reasonCodes()).contains("MISSING_EVALUATION_TIME");

        RefundEligibilityPolicy.Decision duplicateActive = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L,
                        "PENDING_REVIEW", 2, NOW));
        assertThat(duplicateActive.eligible()).isFalse();
        assertThat(duplicateActive.reasonCodes()).contains("DUPLICATE_ACTIVE_REFUND");

        RefundEligibilityPolicy.Decision activeRefund = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L, null, 1, NOW));
        assertThat(activeRefund.eligible()).isFalse();
        assertThat(activeRefund.reasonCodes()).contains("ACTIVE_REFUND_EXISTS");

        RefundEligibilityPolicy.Decision activeWithStatus = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L,
                        "PENDING_REVIEW", 1, NOW));
        assertThat(activeWithStatus.eligible()).isFalse();
        assertThat(activeWithStatus.reasonCodes()).contains("ACTIVE_REFUND_EXISTS");
        assertThat(activeWithStatus.existingRefundStatus()).isEqualTo("PENDING_REVIEW");

        // 最近一笔历史状态单独存在（active_order_id 未占用）不作为在办：与既有 applyRefund 的
        // 在办唯一键语义一致，避免把直接落库的 PROCESSING 行误判为当前在办。
        RefundEligibilityPolicy.Decision latestStatusWithoutActive = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L,
                        "PROCESSING", 0, NOW));
        assertThat(latestStatusWithoutActive.eligible()).isTrue();
        assertThat(latestStatusWithoutActive.existingRefundStatus()).isEqualTo("PROCESSING");

        RefundEligibilityPolicy.Decision rejectedLatest = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.PAID, created, created.plusSeconds(60), 19900L,
                        "REJECTED", 0, NOW));
        assertThat(rejectedLatest.eligible()).isTrue();
        assertThat(rejectedLatest.existingRefundStatus()).isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("可退订单若缺少支付时间也 fail-closed（AC4 明确要求缺 paidAt 异常数据拒绝）")
    void eligibleStatusWithoutPaidAtIsRejected() {
        Instant created = NOW.minus(Duration.ofDays(1));
        RefundEligibilityPolicy.Decision decision = RefundEligibilityPolicy.evaluate(
                input(OrderStatus.SHIPPED, created, null, 19900L, null, 0, NOW));
        assertThat(decision.eligible()).isFalse();
        assertThat(decision.reasons()).isNotEmpty();
        assertThat(decision.maxRefundableFen()).isNull();
    }
}

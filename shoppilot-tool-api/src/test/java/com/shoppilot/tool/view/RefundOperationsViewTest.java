package com.shoppilot.tool.view;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 运营聚合视图的共享契约（S-P1 / 票 246）。
 *
 * <p>它跨 gateway 与 biz-mock 两端序列化，字段名和嵌套形状就是接口本身；
 * 这里把 record 的访问器走一遍，既固定形状，也避免新增契约类把 tool-api 的
 * 行覆盖率地板压到 40% 以下（AC9 不允许下调门槛）。
 */
class RefundOperationsViewTest {

    @Test
    @DisplayName("运营聚合视图保留漏斗恒等式、null 时延与审计字段")
    void operationsViewKeepsContractShape() {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        RefundOperationsView.Funnel funnel = new RefundOperationsView.Funnel(8, 4, 3, 1);
        RefundOperationsView.Review review =
                new RefundOperationsView.Review(7, null, 6, 1, List.of("R-9"));
        RefundOperationsView.Event event = new RefundOperationsView.Event(
                "e1", "REFUND_APPROVED", "R-1", "R-1", "admin", true, now, "放行");

        RefundOperationsView view = new RefundOperationsView(
                now, 7, now.minusSeconds(604_800), 1, funnel, review, List.of(event));

        assertThat(view.generatedAt()).isEqualTo(now);
        assertThat(view.windowDays()).isEqualTo(7);
        assertThat(view.windowStart()).isEqualTo(now.minusSeconds(604_800));
        assertThat(view.pendingTotal()).isEqualTo(1);
        assertThat(view.funnel().proposed())
                .isEqualTo(view.funnel().released() + view.funnel().rejected() + view.funnel().pending());
        assertThat(view.review().averageSeconds()).isNull();
        assertThat(view.review().missingRefundIds()).containsExactly("R-9");
        assertThat(view.recentEvents()).singleElement().satisfies(actual -> {
            assertThat(actual.objectId()).isEqualTo(actual.refundId());
            assertThat(actual.actorAuthenticated()).isTrue();
            assertThat(actual.action()).isEqualTo("REFUND_APPROVED");
        });
    }
}

package com.shoppilot.tool.view;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.List;

/**
 * 退款运营只读聚合（S-P1 / 票 246，契约 {@code plans/s-p1-supervisor-ops.md}）。
 *
 * <p>只收已审核退款与审计事实，不暴露订单/买家字段。时延口径固定为
 * {@code audit.occurredAt - refund.createdAt}（系统里没有 reviewedAt，见契约 §3.1）。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record RefundOperationsView(
        Instant generatedAt,
        int windowDays,
        Instant windowStart,
        long pendingTotal,
        Funnel funnel,
        Review review,
        List<Event> recentEvents) {

    /** 近 N 天 cohort 的退款漏斗；恒有 {@code proposed = released + rejected + pending}。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Funnel(long proposed, long released, long rejected, long pending) {
    }

    /**
     * 审批时延与审计完整性。{@code averageSeconds} 无样本时为 null；
     * {@code missingRefundIds} 最多 20 个，{@code missing} 是完整缺口数。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Review(long reviewed, Double averageSeconds, long complete, long missing,
                         List<String> missingRefundIds) {
    }

    /** 最近退款审计事件；{@code objectId} 与 {@code refundId} 同值，保留两格便于前端直读。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Event(String eventId, String action, String objectId, String refundId,
                        String actor, boolean actorAuthenticated, Instant occurredAt, String detail) {
    }
}

package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.AuditEventRow;
import com.shoppilot.bizmock.domain.Refund;
import com.shoppilot.bizmock.repo.AuditEventRowRepository;
import com.shoppilot.bizmock.repo.RefundRepository;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.view.RefundOperationsView;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退款运营只读聚合（S-P1 / 票 246）。
 *
 * <p>口径逐字取自冻结契约 §3.1：待审总数不限窗口；时延 = 审计 {@code occurredAt} 减去
 * 退款 {@code createdAt}；漏斗 cohort 是近 N 天创建的退款；审计完整性要求恰好一条匹配事件、
 * actor 非空且已认证。没有 {@code reviewedAt}，所以时延是推导值，不是审核员操作耗时。
 *
 * <p>读审计前先 {@link AuditService#drain()}：这是既有的惰性收流读路径，不是本票新增写路径。
 * 业务表（refunds / orders / tickets）一行不写。
 */
@Service
public class RefundOperationsService {

    private static final String PENDING_REVIEW = "PENDING_REVIEW";
    private static final String PROCESSING = "PROCESSING";
    private static final String REJECTED = "REJECTED";
    private static final List<String> REVIEW_ACTIONS =
            List.of(AuditActions.REFUND_APPROVED, AuditActions.REFUND_REJECTED);
    private static final int MAX_MISSING_IDS = 20;

    private final RefundRepository refundRepository;
    private final AuditEventRowRepository auditRepository;
    private final AuditService auditService;

    public RefundOperationsService(RefundRepository refundRepository, AuditEventRowRepository auditRepository,
                                   AuditService auditService) {
        this.refundRepository = refundRepository;
        this.auditRepository = auditRepository;
        this.auditService = auditService;
    }

    @Transactional(readOnly = true)
    public RefundOperationsView operations(int requestedDays, int requestedAuditLimit) {
        int windowDays = Math.max(1, Math.min(requestedDays, 30));
        // 契约 §3.1 第 7 条把「最近 20 条」写死；超过 20 也夹到 20，不放大响应面。
        int auditLimit = Math.max(1, Math.min(requestedAuditLimit, 20));
        Instant generatedAt = Instant.now();
        Instant windowStart = generatedAt.minus(windowDays, ChronoUnit.DAYS);

        // 与 /api/audit 同一条读路径：先收流，再查表。
        auditService.drain();

        List<Refund> cohort =
                refundRepository.findByCreatedAtGreaterThanEqualOrderByCreatedAtAsc(windowStart);
        long pendingTotal = refundRepository.countByStatus(PENDING_REVIEW);

        Map<String, List<AuditEventRow>> eventsByRefund = new LinkedHashMap<>();
        for (AuditEventRow event : auditRepository
                .findByActionInAndOccurredAtGreaterThanEqualOrderByOccurredAtDesc(REVIEW_ACTIONS, windowStart)) {
            eventsByRefund.computeIfAbsent(event.getObjectId(), ignored -> new ArrayList<>()).add(event);
        }

        long released = 0;
        long rejected = 0;
        long pending = 0;
        long reviewed = 0;
        long complete = 0;
        long latencySamples = 0;
        double latencySumSeconds = 0;
        List<String> missingRefundIds = new ArrayList<>();

        for (Refund refund : cohort) {
            switch (refund.getStatus()) {
                case PROCESSING -> released++;
                case REJECTED -> rejected++;
                case PENDING_REVIEW -> pending++;
                default -> {
                    // 状态机只有三态；未知状态不并入漏斗分母。
                }
            }
            if (!PROCESSING.equals(refund.getStatus()) && !REJECTED.equals(refund.getStatus())) {
                continue;
            }
            reviewed++;

            List<AuditEventRow> matches = eventsByRefund
                    .getOrDefault(String.valueOf(refund.getId()), List.of()).stream()
                    .filter(event -> !event.getOccurredAt().isBefore(refund.getCreatedAt()))
                    .toList();
            AuditEventRow earliest = matches.stream()
                    .min(Comparator.comparing(AuditEventRow::getOccurredAt))
                    .orElse(null);

            boolean exactlyOne = matches.size() == 1;
            boolean actorPresent = earliest != null
                    && earliest.getActor() != null && !earliest.getActor().isBlank();
            boolean authenticated = earliest != null && earliest.isActorAuthenticated();
            if (exactlyOne && actorPresent && authenticated) {
                complete++;
            } else if (missingRefundIds.size() < MAX_MISSING_IDS) {
                missingRefundIds.add(String.valueOf(refund.getId()));
            }
            if (earliest != null) {
                latencySumSeconds += Duration.between(refund.getCreatedAt(), earliest.getOccurredAt())
                        .toMillis() / 1000.0;
                latencySamples++;
            }
        }

        Double averageSeconds = latencySamples == 0
                ? null
                : Math.round((latencySumSeconds / latencySamples) * 10.0) / 10.0;

        List<RefundOperationsView.Event> recentEvents = auditRepository
                .findByActionInOrderByOccurredAtDesc(REVIEW_ACTIONS, PageRequest.of(0, auditLimit)).stream()
                .map(RefundOperationsService::toEvent)
                .toList();

        return new RefundOperationsView(
                generatedAt,
                windowDays,
                windowStart,
                pendingTotal,
                new RefundOperationsView.Funnel(cohort.size(), released, rejected, pending),
                new RefundOperationsView.Review(reviewed, averageSeconds, complete, reviewed - complete,
                        missingRefundIds),
                recentEvents);
    }

    private static RefundOperationsView.Event toEvent(AuditEventRow row) {
        return new RefundOperationsView.Event(
                row.getEventId(),
                row.getAction(),
                row.getObjectId(),
                row.getObjectId(),
                row.getActor(),
                row.isActorAuthenticated(),
                row.getOccurredAt(),
                row.getDetail());
    }
}

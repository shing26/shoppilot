package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.Refund;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RefundRepository extends JpaRepository<Refund, Long> {

    Optional<Refund> findByOrderIdAndIdempotencyToken(String orderId, String idempotencyToken);

    /** 在办退款（2026-10-22 评审 P0）：active_order_id 唯一索引的业务侧查询。 */
    Optional<Refund> findByActiveOrderId(String activeOrderId);

    long countByOrderId(String orderId);

    /** 审核队列（ADR 0047）：租户由实体上的 {@code @TenantId} 自动拼接，这里只按状态取。 */
    List<Refund> findByStatusOrderByCreatedAtAsc(String status);

    /** 订单最近一笔退款（票 60）：订单详情要带上它的审核态，供买家读回。 */
    Optional<Refund> findFirstByOrderIdOrderByCreatedAtDesc(String orderId);

    /** 运营漏斗的 cohort（票 246）：租户由 {@code @TenantId} 自动拼接，只按创建时间取窗口。 */
    List<Refund> findByCreatedAtGreaterThanEqualOrderByCreatedAtAsc(Instant createdAt);

    /** 待审核总数（票 246）：不限窗口，与队列口径一致。 */
    long countByStatus(String status);
}

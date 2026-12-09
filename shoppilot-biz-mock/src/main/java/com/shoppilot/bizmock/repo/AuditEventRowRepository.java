package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.AuditEventRow;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

public interface AuditEventRowRepository extends JpaRepository<AuditEventRow, Long> {

    /** 上限由调用方用 Pageable 给：派生查询不接受末尾的 int 参数。 */
    List<AuditEventRow> findByOrderByOccurredAtDesc(Pageable pageable);

    List<AuditEventRow> findByActionOrderByOccurredAtDesc(String action, Pageable pageable);

    /** 运营窗口内的退款审批事件（票 246）；租户由 {@code @TenantId} 自动拼接。 */
    List<AuditEventRow> findByActionInAndOccurredAtGreaterThanEqualOrderByOccurredAtDesc(
            Collection<String> actions, Instant occurredAt);

    /** 最近 N 条退款审批事件（票 246）。 */
    List<AuditEventRow> findByActionInOrderByOccurredAtDesc(Collection<String> actions, Pageable pageable);
}

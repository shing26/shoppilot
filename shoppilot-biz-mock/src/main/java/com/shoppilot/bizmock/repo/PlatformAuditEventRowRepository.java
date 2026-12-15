package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.PlatformAuditEventRow;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface PlatformAuditEventRowRepository extends JpaRepository<PlatformAuditEventRow, String> {

    List<PlatformAuditEventRow> findByOrderByOccurredAtDesc(Pageable pageable);

    List<PlatformAuditEventRow> findByActionOrderByOccurredAtDesc(String action, Pageable pageable);

    List<PlatformAuditEventRow> findByActorOrderByOccurredAtDesc(String actor, Pageable pageable);

    /**
     * SP-5：action / actor / objectId 按 AND 组合，null 条件忽略；按发生时间倒序。
     * 不改表、不加索引；调用方负责把空白归一为 null。
     */
    @Query("""
            select r from PlatformAuditEventRow r
            where (:action is null or r.action = :action)
              and (:actor is null or r.actor = :actor)
              and (:objectId is null or r.objectId = :objectId)
            order by r.occurredAt desc
            """)
    List<PlatformAuditEventRow> search(@Param("action") String action,
                                       @Param("actor") String actor,
                                       @Param("objectId") String objectId,
                                       Pageable pageable);
}

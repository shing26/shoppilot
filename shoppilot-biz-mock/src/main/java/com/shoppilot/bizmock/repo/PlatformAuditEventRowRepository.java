package com.shoppilot.bizmock.repo;

import com.shoppilot.bizmock.domain.PlatformAuditEventRow;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface PlatformAuditEventRowRepository extends JpaRepository<PlatformAuditEventRow, String> {

    List<PlatformAuditEventRow> findByOrderByOccurredAtDesc(Pageable pageable);

    List<PlatformAuditEventRow> findByActionOrderByOccurredAtDesc(String action, Pageable pageable);

    List<PlatformAuditEventRow> findByActorOrderByOccurredAtDesc(String actor, Pageable pageable);
}

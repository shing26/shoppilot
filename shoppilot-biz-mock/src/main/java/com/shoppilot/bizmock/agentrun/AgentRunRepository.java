package com.shoppilot.bizmock.agentrun;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Optional;

public interface AgentRunRepository extends JpaRepository<AgentRun, String> {

    /** 查询与保留期共用同一条时间边界；租户过滤由 {@code @TenantId} 自动拼接。 */
    Optional<AgentRun> findByAnswerIdAndCreatedAtGreaterThanEqual(String answerId, Instant cutoff);
}

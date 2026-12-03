package com.shoppilot.bizmock.agentrun;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** 每日清理超过 30 天的 Agent Run；测试直接调用 {@link AgentRunService#purgeExpired(Instant)}。 */
@Component
public class AgentRunRetentionScheduler {

    private static final Logger log = LoggerFactory.getLogger(AgentRunRetentionScheduler.class);

    private final AgentRunService service;

    public AgentRunRetentionScheduler(AgentRunService service) {
        this.service = service;
    }

    @Scheduled(cron = "${shoppilot.agent-run.retention-cron:0 15 3 * * *}")
    public void purge() {
        int deleted = service.purgeExpired(Instant.now());
        if (deleted > 0) {
            log.info("Agent Run 保留期清理完成：删除 {} 条（30 天边界）", deleted);
        }
    }
}

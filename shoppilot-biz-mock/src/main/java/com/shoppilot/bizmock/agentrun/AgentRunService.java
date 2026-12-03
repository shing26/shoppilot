package com.shoppilot.bizmock.agentrun;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Agent Run 留档的写入、查询与 30 天保留边界（SP-2）。
 */
@Service
public class AgentRunService {

    public static final Duration RETENTION = Duration.ofDays(30);
    private static final Set<String> TRACE_KEYS = Set.of("state", "elapsedMillis");
    private static final Set<String> PLAN_KEYS =
            Set.of("tool", "status", "latencyMillis", "attempt", "reflection");
    private static final Set<String> CITATION_KEYS = Set.of("ruleId", "heading", "doc");

    private final AgentRunRepository repository;
    private final ObjectMapper mapper;
    private final JdbcTemplate jdbc;

    public AgentRunService(AgentRunRepository repository, ObjectMapper mapper, JdbcTemplate jdbc) {
        this.repository = repository;
        this.mapper = mapper;
        this.jdbc = jdbc;
    }

    /** 同一 answerId 重写为 upsert：更新时间字段，但不产生第二行，也不刷新首次 created_at。 */
    @Transactional
    public AgentRunView upsert(AgentRunRequest request) {
        String tenantId = TenantContextHolder.tenantId();
        String answerId = require(request.answerId(), "answerId", 64);
        String customerId = require(request.customerId(), "customerId", 32);
        String conversationId = require(request.conversationId(), "conversationId", 64);
        // 存储边界再做一次白名单：即使上游快照构造出错，也不让工具入参、检索片段、
        // prompt 或模型原始输出落进 *_json。网关侧的构造是第一道，这里是最后一道。
        String traceJson = json(request.trace(), "trace", TRACE_KEYS);
        String planJson = json(request.plan(), "plan", PLAN_KEYS);
        String citationsJson = json(request.citations(), "citations", CITATION_KEYS);

        AgentRun saved = repository.findById(answerId)
                .filter(existing -> tenantId.equals(existing.getTenantId()))
                .map(existing -> {
                    existing.update(customerId, conversationId, truncate(request.intent(), 32),
                            truncate(request.fallbackReason(), 40), truncate(request.cacheLayer(), 16),
                            request.degraded(), truncate(request.promptVersion(), 32),
                            traceJson, planJson, citationsJson);
                    return repository.save(existing);
                })
                .orElseGet(() -> repository.save(new AgentRun(answerId, tenantId, customerId, conversationId,
                        truncate(request.intent(), 32), truncate(request.fallbackReason(), 40),
                        truncate(request.cacheLayer(), 16), request.degraded(),
                        truncate(request.promptVersion(), 32), traceJson, planJson, citationsJson, Instant.now())));
        return toView(saved);
    }

    /**
     * 查询同时应用保留期边界：超过 30 天的记录在清理任务跑之前也不可见。
     */
    @Transactional(readOnly = true)
    public Optional<AgentRunView> findVisible(String answerId, Instant now) {
        if (answerId == null || answerId.isBlank() || answerId.length() > 64) {
            return Optional.empty();
        }
        Instant cutoff = now.minus(RETENTION);
        return repository.findByAnswerIdAndCreatedAtGreaterThanEqual(answerId, cutoff).map(this::toView);
    }

    /** 供调度器与测试共用：删除严格早于 cutoff 的行，返回删除条数。 */
    @Transactional
    public int purgeExpired(Instant now) {
        // 原生 SQL 绕开 @TenantId：清理是跨租户的平台任务，调度线程没有请求租户上下文。
        return jdbc.update("delete from agent_runs where created_at < ?",
                Timestamp.from(now.minus(RETENTION)));
    }

    private String json(List<?> value, String field, Set<String> allowedKeys) {
        List<Map<String, Object>> rows = new ArrayList<>();
        if (value != null) {
            for (Object item : value) {
                if (!(item instanceof Map<?, ?> raw)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                for (String key : allowedKeys) {
                    if (raw.containsKey(key)) {
                        row.put(key, raw.get(key));
                    }
                }
                rows.add(row);
            }
        }
        try {
            return mapper.writeValueAsString(rows);
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException(field + " 不是可序列化的快照", failure);
        }
    }

    private static String require(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 必填");
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw new IllegalArgumentException(field + " 超过 " + max + " 字");
        }
        return trimmed;
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    private AgentRunView toView(AgentRun run) {
        return new AgentRunView(run.getAnswerId(), run.getTenantId(), run.getCustomerId(),
                run.getConversationId(), run.getIntent(), run.getFallbackReason(), run.getCacheLayer(),
                run.isDegraded(), run.getPromptVersion(), readList(run.getTraceJson()),
                readList(run.getPlanJson()), readList(run.getCitationsJson()), run.getCreatedAt());
    }

    private List<Object> readList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, mapper.getTypeFactory()
                    .constructCollectionType(List.class, Object.class));
        } catch (JsonProcessingException unreadable) {
            return List.of();
        }
    }

    public record AgentRunRequest(String answerId, String customerId, String conversationId, String intent,
                                  String fallbackReason, String cacheLayer, boolean degraded,
                                  String promptVersion, List<?> trace, List<?> plan, List<?> citations) {
    }

    public record AgentRunView(String answerId, String tenantId, String customerId, String conversationId,
                               String intent, String fallbackReason, String cacheLayer, boolean degraded,
                               String promptVersion, List<Object> trace, List<Object> plan,
                               List<Object> citations, Instant createdAt) {
    }
}

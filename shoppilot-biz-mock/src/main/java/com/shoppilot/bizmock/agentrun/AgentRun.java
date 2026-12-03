package com.shoppilot.bizmock.agentrun;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.TenantId;

import java.time.Instant;

/**
 * 一次回答的运行轨迹留档（SP-2）。
 *
 * <p>本表只接白名单快照；工具入参、检索片段、prompt 与模型原始输出不得进入任何
 * {@code *_json} 列。网关负责构造快照，本服务只按既定列读写。
 */
@Entity
@Table(name = "agent_runs", indexes = {
        @Index(name = "idx_agent_runs_owner_time", columnList = "tenant_id,customer_id,created_at"),
        @Index(name = "idx_agent_runs_created", columnList = "created_at")
})
public class AgentRun {

    @Id
    @Column(name = "answer_id", length = 64)
    private String answerId;

    @TenantId
    @Column(name = "tenant_id", nullable = false, length = 32)
    private String tenantId;

    @Column(name = "customer_id", nullable = false, length = 32)
    private String customerId;

    @Column(name = "conversation_id", nullable = false, length = 64)
    private String conversationId;

    @Column(name = "intent", length = 32)
    private String intent;

    @Column(name = "fallback_reason", length = 40)
    private String fallbackReason;

    @Column(name = "cache_layer", length = 16)
    private String cacheLayer;

    @Column(name = "degraded", nullable = false)
    private boolean degraded;

    @Column(name = "prompt_version", length = 32)
    private String promptVersion;

    @Column(name = "trace_json", length = 65535)
    private String traceJson;

    @Column(name = "plan_json", length = 65535)
    private String planJson;

    @Column(name = "citations_json", length = 65535)
    private String citationsJson;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected AgentRun() {
    }

    public AgentRun(String answerId, String tenantId, String customerId, String conversationId,
                    String intent, String fallbackReason, String cacheLayer, boolean degraded,
                    String promptVersion, String traceJson, String planJson, String citationsJson,
                    Instant createdAt) {
        this.answerId = answerId;
        this.tenantId = tenantId;
        this.customerId = customerId;
        this.conversationId = conversationId;
        this.intent = intent;
        this.fallbackReason = fallbackReason;
        this.cacheLayer = cacheLayer;
        this.degraded = degraded;
        this.promptVersion = promptVersion;
        this.traceJson = traceJson;
        this.planJson = planJson;
        this.citationsJson = citationsJson;
        this.createdAt = createdAt;
    }

    public void update(String customerId, String conversationId, String intent, String fallbackReason,
                       String cacheLayer, boolean degraded, String promptVersion, String traceJson,
                       String planJson, String citationsJson) {
        this.customerId = customerId;
        this.conversationId = conversationId;
        this.intent = intent;
        this.fallbackReason = fallbackReason;
        this.cacheLayer = cacheLayer;
        this.degraded = degraded;
        this.promptVersion = promptVersion;
        this.traceJson = traceJson;
        this.planJson = planJson;
        this.citationsJson = citationsJson;
    }

    public String getAnswerId() {
        return answerId;
    }

    public String getTenantId() {
        return tenantId;
    }

    public String getCustomerId() {
        return customerId;
    }

    public String getConversationId() {
        return conversationId;
    }

    public String getIntent() {
        return intent;
    }

    public String getFallbackReason() {
        return fallbackReason;
    }

    public String getCacheLayer() {
        return cacheLayer;
    }

    public boolean isDegraded() {
        return degraded;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public String getTraceJson() {
        return traceJson;
    }

    public String getPlanJson() {
        return planJson;
    }

    public String getCitationsJson() {
        return citationsJson;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}

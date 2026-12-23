package com.shoppilot.gateway.copilot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.audit.AuditActions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 坐席 Copilot 决策审计写入（AC-COPILOT-1）：复用 biz-mock 的 {@code POST /api/audit} 与内部凭证。
 *
 * <p>只记租户（由 {@link TenantContext} 提供并随 {@code X-Tenant-Id} 下发）、会话、操作者、草稿标识、
 * 决策与引用计数；不记回复正文、摘要原文或手机号/地址等 PII。写入失败只告警，不阻塞人工回复。
 */
@Component
public class CopilotAudit {

    private static final Logger log = LoggerFactory.getLogger(CopilotAudit.class);

    public static final String ADOPTED = AuditActions.COPILOT_DRAFT_ADOPTED;
    public static final String MODIFIED = AuditActions.COPILOT_DRAFT_MODIFIED;
    public static final String REJECTED = AuditActions.COPILOT_DRAFT_REJECTED;

    private final ObjectMapper mapper;
    private final GatewayProperties properties;
    private final HttpClient http;

    public CopilotAudit(ObjectMapper mapper, GatewayProperties properties, HttpClient http) {
        this.mapper = mapper;
        this.properties = properties;
        this.http = http;
    }

    public void publish(String tenantId, String conversationId, String draftId,
                        String decision, int citationCount) {
        if (tenantId == null || tenantId.isBlank() || decision == null || decision.isBlank()) {
            return;
        }
        TenantContext.Identity identity = TenantContext.present() ? TenantContext.current() : null;
        String actor = identity == null || identity.actor() == null || identity.actor().isBlank()
                ? AuditActions.SYSTEM_ACTOR : identity.actor();
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("action", decision);
        body.put("objectType", "conversation");
        body.put("objectId", conversationId == null ? "" : conversationId);
        body.put("detail", "conversation=" + safe(conversationId)
                + " draftId=" + safe(draftId)
                + " decision=" + decision
                + " citationCount=" + Math.max(0, citationCount));
        GatewayProperties.BizMock config = properties.bizmock();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/api/audit"))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken())
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Customer-Id", identity == null || identity.customerId() == null
                            ? "" : identity.customerId())
                    .header("X-Actor", actor)
                    .header("X-Actor-Authenticated", identity != null ? "true" : "false")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                log.warn("写入 Copilot 审计失败 status={} body={}", response.statusCode(), response.body());
            }
        } catch (Exception failure) {
            log.warn("写入 Copilot 审计异常: {}", failure.getMessage());
        }
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replaceAll("[\\s=]+", "_");
    }
}

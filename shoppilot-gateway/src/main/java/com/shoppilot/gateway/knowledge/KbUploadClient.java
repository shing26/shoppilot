package com.shoppilot.gateway.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.web.ApiError;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.ActorHeaders;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AC-KB-1：网关到 biz-mock 的批量 FAQ 客户端。
 *
 * <p>与既有发布状态客户端同口径：内部令牌 + 已验签租户/操作人，不让浏览器直连 biz-mock。
 * biz-mock 的业务 404/409 保留 {@code {"error": "..."}}；连接/5xx 统一翻成网关 502 信封。
 */
@Component
public class KbUploadClient {

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;

    public KbUploadClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
    }

    public Batch create(String sourceName, String format, List<EntryInput> entries) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sourceName", sourceName);
        body.put("format", format);
        body.put("entries", entries);
        return toBatch(send("POST", "/api/knowledge/uploads", body, "创建上传批次"));
    }

    public List<Summary> list() {
        JsonNode root = send("GET", "/api/knowledge/uploads", null, "读取上传批次");
        if (!root.isArray()) {
            throw upstreamFailure("读取上传批次", 502, "biz-mock 返回的不是数组");
        }
        List<Summary> summaries = new ArrayList<>();
        for (JsonNode row : root) {
            summaries.add(new Summary(
                    text(row, "batchId"),
                    text(row, "sourceName"),
                    text(row, "format"),
                    text(row, "state"),
                    nullableText(row, "publishState"),
                    nullableLong(row, "publishTargetEpoch"),
                    nullableText(row, "publishError"),
                    row.path("entryCount").asInt(),
                    nullableText(row, "createdAt")));
        }
        return List.copyOf(summaries);
    }

    public Batch get(String batchId) {
        return toBatch(send("GET", "/api/knowledge/uploads/" + encode(batchId), null, "读取上传批次"));
    }

    public Batch acceptPublish(String batchId) {
        return toBatch(send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/publish",
                null, "受理上传批次发布"));
    }

    public Batch acceptRollback(String batchId) {
        return toBatch(send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/rollback",
                null, "受理上传批次回滚"));
    }

    public void markEffective(String batchId, long targetEpoch, long kbEpoch) {
        send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/effective",
                epochs(targetEpoch, kbEpoch), "标记上传批次生效");
    }

    public void markFailed(String batchId, long targetEpoch, long kbEpoch, String error) {
        Map<String, Object> body = epochs(targetEpoch, kbEpoch);
        body.put("error", error == null ? "" : error);
        send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/failed", body, "标记上传批次失败");
    }

    public void markRolledBack(String batchId, long targetEpoch, long kbEpoch) {
        send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/rolled-back",
                epochs(targetEpoch, kbEpoch), "标记上传批次已回滚");
    }

    public void markRollbackFailed(String batchId, long targetEpoch, long kbEpoch, String error) {
        Map<String, Object> body = epochs(targetEpoch, kbEpoch);
        body.put("error", error == null ? "" : error);
        send("POST", "/api/knowledge/uploads/" + encode(batchId) + "/rollback-failed",
                body, "恢复上传批次生效状态");
    }

    private JsonNode send(String method, String path, Object body, String action) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json");
            addIdentityHeaders(builder);
            HttpRequest.BodyPublisher publisher = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body));
            builder.method(method, publisher);
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) {
                return response.body() == null || response.body().isBlank()
                        ? mapper.createObjectNode()
                        : mapper.readTree(response.body());
            }
            String downstreamCode = downstreamError(response.body());
            if (response.statusCode() == 404 || response.statusCode() == 409) {
                throw new KbUploadException(response.statusCode(), downstreamCode,
                        action + "被 biz-mock 拒绝（" + response.statusCode() + "）", true);
            }
            throw upstreamFailure(action, response.statusCode(), response.body());
        } catch (KbUploadException explicit) {
            throw explicit;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw upstreamFailure(action, 0, "被中断");
        } catch (Exception unavailable) {
            throw upstreamFailure(action, 0, unavailable.getMessage());
        }
    }

    private void addIdentityHeaders(HttpRequest.Builder builder) {
        TenantContext.Identity identity = TenantContext.current();
        Actor actor = identity.accountId() == null || identity.accountId().isBlank()
                ? Actor.of("system")
                : Actor.authenticated(identity.actor());
        builder.header("X-Internal-Token", config.internalToken())
                .header("X-Tenant-Id", identity.tenantId())
                .header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId())
                .header(ActorHeaders.ACTOR, actor.name())
                .header(ActorHeaders.ACTOR_AUTHENTICATED, String.valueOf(actor.authenticated()));
    }

    private KbUploadException upstreamFailure(String action, int status, String detail) {
        String suffix = status > 0 ? "（biz-mock " + status + "）" : "";
        String reason = detail == null || detail.isBlank() ? "" : "：" + detail;
        return new KbUploadException(502, ApiError.DOWNSTREAM_UNREACHABLE,
                action + "失败" + suffix + reason, false);
    }

    private String downstreamError(String body) {
        try {
            JsonNode root = mapper.readTree(body);
            String error = root.path("error").asText("");
            return error.isBlank() ? "upload.conflict" : error;
        } catch (Exception ignored) {
            return "upload.conflict";
        }
    }

    private Batch toBatch(JsonNode row) {
        if (!row.isObject()) {
            throw upstreamFailure("解析上传批次", 502, "biz-mock 返回的不是对象");
        }
        List<Entry> entries = new ArrayList<>();
        for (JsonNode item : row.path("entries")) {
            entries.add(new Entry(
                    text(item, "id"),
                    text(item, "title"),
                    text(item, "body"),
                    text(item, "intent"),
                    text(item, "domain"),
                    text(item, "scope"),
                    text(item, "status"),
                    nullableText(item, "publishState"),
                    nullableLong(item, "publishTargetEpoch")));
        }
        return new Batch(
                text(row, "batchId"),
                text(row, "sourceName"),
                text(row, "format"),
                text(row, "state"),
                nullableText(row, "publishState"),
                nullableLong(row, "publishTargetEpoch"),
                nullableText(row, "publishError"),
                row.path("entryCount").asInt(entries.size()),
                nullableText(row, "createdAt"),
                List.copyOf(entries));
    }

    private static Map<String, Object> epochs(long targetEpoch, long kbEpoch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetEpoch", targetEpoch);
        body.put("kbEpoch", kbEpoch);
        return body;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static Long nullableLong(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asLong();
    }

    public record EntryInput(String title, String body, String intent, String domain) {
    }

    public record Entry(String id, String title, String body, String intent, String domain,
                        String scope, String status, String publishState, Long publishTargetEpoch) {
    }

    public record Batch(String batchId, String sourceName, String format, String state,
                        String publishState, Long publishTargetEpoch, String publishError,
                        int entryCount, String createdAt, List<Entry> entries) {
    }

    public record Summary(String batchId, String sourceName, String format, String state,
                          String publishState, Long publishTargetEpoch, String publishError,
                          int entryCount, String createdAt) {
    }
}

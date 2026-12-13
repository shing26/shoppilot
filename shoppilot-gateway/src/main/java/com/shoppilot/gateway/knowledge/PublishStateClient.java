package com.shoppilot.gateway.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.ActorHeaders;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * B14-SP / ADR 0092：网关到 biz-mock 的发布子状态读写客户端。
 *
 * <p>刻意不复用 {@code BizMockClient}：那条路套了工具语义的熔断，失败会被翻译成给模型看的
 * {@code ToolStatus}；发布编排要的是「写成功还是没成功」的二值事实，失败必须显式抛错落到 FAILED，
 * 不能被熔断包装成可降级的工具结果。全程带内部令牌 + 租户/操作人头，归属检查在 biz-mock 侧做。
 */
@Component
public class PublishStateClient {

    private final HttpClient http;
    private final ObjectMapper mapper;
    private final GatewayProperties.BizMock config;

    public PublishStateClient(HttpClient http, ObjectMapper mapper, GatewayProperties properties) {
        this.http = http;
        this.mapper = mapper;
        this.config = properties.bizmock();
    }

    /** 编排在锁内读单条修订：跨租户由 biz-mock 回 404，这里转成「不存在」异常。 */
    public Revision fetch(String id) {
        HttpRequest request = builder("/api/knowledge/revisions/" + id).GET().build();
        JsonNode root = send(request, "读取修订");
        return new Revision(
                root.path("id").asText(),
                root.path("tenantId").asText(),
                root.path("title").asText(),
                root.path("body").asText(),
                root.path("intent").asText(),
                root.path("domain").asText(),
                root.path("scope").asText(),
                root.path("publishState").asText(null),
                root.hasNonNull("publishTargetEpoch") ? root.path("publishTargetEpoch").asLong() : null);
    }

    /** 回报生效：写 EFFECTIVE 审计由 biz-mock 完成（objectId/detail 统一在一处）。 */
    public void markEffective(String id, long targetEpoch, long kbEpoch) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetEpoch", targetEpoch);
        body.put("kbEpoch", kbEpoch);
        send(builder("/api/knowledge/revisions/" + id + "/effective")
                .POST(HttpRequest.BodyPublishers.ofString(write(body))).build(), "标记生效");
    }

    /**
     * 回报失败：写 PUBLISH_FAILED 审计由 biz-mock 完成。
     *
     * <p>{@code kbEpoch} 是失败时的**当前**纪元（失败不推进纪元），必须与 {@code targetEpoch}
     * 分开记：审计 detail 若把目标纪元写成现状，读证据的人会以为纪元已经动过（契约 §3.3）。
     */
    public void markFailed(String id, long targetEpoch, long kbEpoch, String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("targetEpoch", targetEpoch);
        body.put("kbEpoch", kbEpoch);
        body.put("error", error == null ? "" : error);
        send(builder("/api/knowledge/revisions/" + id + "/failed")
                .POST(HttpRequest.BodyPublishers.ofString(write(body))).build(), "标记失败");
    }

    private HttpRequest.Builder builder(String path) {
        TenantContext.Identity identity = TenantContext.current();
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                .timeout(config.readTimeout())
                .header("Content-Type", "application/json")
                .header("X-Internal-Token", config.internalToken())
                .header("X-Tenant-Id", identity.tenantId())
                .header("X-Customer-Id", identity.customerId() == null ? "" : identity.customerId());
        // 发布是带责任人的动作：操作人从网关已验签令牌取，不让自报头冒充（ADR 0058）。
        Actor actor = actorOf(identity);
        b.header(ActorHeaders.ACTOR, actor.name());
        b.header(ActorHeaders.ACTOR_AUTHENTICATED, String.valueOf(actor.authenticated()));
        return b;
    }

    private static Actor actorOf(TenantContext.Identity identity) {
        return identity.accountId() == null || identity.accountId().isBlank()
                ? Actor.of("system")
                : Actor.authenticated(identity.actor());
    }

    private JsonNode send(HttpRequest request, String action) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                throw new IllegalStateException("修订不存在或不属于本店（404）");
            }
            if (response.statusCode() / 100 != 2) {
                throw new IllegalStateException(action + "失败：biz-mock 返回 " + response.statusCode()
                        + " " + response.body());
            }
            return response.body() == null || response.body().isBlank()
                    ? mapper.createObjectNode()
                    : mapper.readTree(response.body());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(action + "失败（biz-mock 不可达）：" + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(action + "失败（被中断）", e);
        }
    }

    private String write(Map<String, Object> body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalStateException("发布回报请求无法序列化", e);
        }
    }

    /** 编排需要的修订字段，与 biz-mock RevisionView 对齐。 */
    public record Revision(String id, String tenantId, String title, String body, String intent, String domain,
                           String scope, String publishState, Long publishTargetEpoch) {
    }
}

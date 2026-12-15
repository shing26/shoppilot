package com.shoppilot.bizmock;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B14-SP / ADR 0092：发布子状态、重复发布 409、失败重试与审计落点（AC4 / AC5）。
 *
 * <p>钉的是 biz-mock 这一侧的状态机与留痕：发布受理 → PENDING；回报 → EFFECTIVE / FAILED；
 * FAILED 才能 retry 且 retry 复用原 id；EFFECTIVE / PENDING 重复发布 409 带机器可读错误码；
 * 跨租户一律 404（不确认存在）；两个新审计动作的 objectId / detail 口径。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "shoppilot.bizmock.seed.orders=10",
        "shoppilot.bizmock.seed.customers=5",
        "shoppilot.bizmock.internal-token=test-internal"
})
class KnowledgeRevisionPublishStateTest {

    private static final String TOKEN = "test-internal";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @TestConfiguration
    static class InMemoryChannelWiring {
        @Bean
        @Primary
        AuditChannel auditChannel() {
            return new InMemoryAuditChannel();
        }
    }

    @Test
    @DisplayName("发布受理 → PENDING；重复发布 409 in_progress；回报 → EFFECTIVE；再发布 409 effective")
    void publishMovesThroughPendingToEffective() throws Exception {
        String revision = submit("C301", "krp-conv-1", "生鲜破损理赔补充",
                "## 破损理赔\n\n签收后 48 小时内拍照可申请全额理赔，本店按 48 小时受理。");

        JsonNode pending = json(publish(revision, "T001").body());
        assertThat(pending.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(pending.path("publishState").asText()).isEqualTo("PENDING");
        assertThat(pending.path("publishTargetEpoch").isNull()).isTrue();

        HttpResponse<String> duplicate = publish(revision, "T001");
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(json(duplicate.body()).path("error").asText()).isEqualTo("revision.publish.in_progress");

        JsonNode effective = json(markEffective(revision, 5, 5, "T001").body());
        assertThat(effective.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishTargetEpoch").asLong()).isEqualTo(5);

        HttpResponse<String> afterEffective = publish(revision, "T001");
        assertThat(afterEffective.statusCode()).isEqualTo(409);
        assertThat(json(afterEffective.body()).path("error").asText()).isEqualTo("revision.effective");

        JsonNode listed = getOne(revision, "T001");
        assertThat(listed.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(listed.path("publishTargetEpoch").asLong()).isEqualTo(5);

        JsonNode publishedAudits = audit("KNOWLEDGE_REVISION_PUBLISHED", "T001");
        assertThat(rowsFor(publishedAudits, revision)).hasSize(1);
        assertThat(rowsFor(publishedAudits, revision).get(0).path("actor").asText()).isEqualTo("agent-1");

        JsonNode effectiveAudits = audit("KNOWLEDGE_REVISION_EFFECTIVE", "T001");
        JsonNode event = rowsFor(effectiveAudits, revision).get(0);
        assertThat(event.path("actor").asText()).isEqualTo("agent-1");
        assertThat(event.path("detail").asText())
                .contains("targetEpoch=5")
                .contains("kbEpoch=5")
                .contains("result=EFFECTIVE");
    }

    @Test
    @DisplayName("失败 → FAILED + 审计；原 id 重试回 PENDING；再回报 EFFECTIVE")
    void failedRevisionIsRetryable() throws Exception {
        String revision = submit("C302", "krp-conv-2", "退货时效补充",
                "## 退货时效\n\n签收后七天内可申请无理由退货，到账时间以支付渠道为准。");
        publish(revision, "T001");

        JsonNode failed = json(markFailed(revision, 5, 4, "ES 索引失败（测试 seam）", "T001").body());
        assertThat(failed.path("publishState").asText()).isEqualTo("FAILED");
        assertThat(failed.path("publishError").asText()).contains("测试 seam");
        assertThat(failed.path("publishTargetEpoch").asLong()).isEqualTo(5);

        JsonNode failedAudits = audit("KNOWLEDGE_REVISION_PUBLISH_FAILED", "T001");
        JsonNode failedEvent = rowsFor(failedAudits, revision).get(0);
        assertThat(failedEvent.path("detail").asText())
                .contains("targetEpoch=5")
                .contains("kbEpoch=4")
                .contains("result=FAILED")
                .contains("ES 索引失败");

        JsonNode retried = json(retry(revision, "T001").body());
        assertThat(retried.path("publishState").asText()).isEqualTo("PENDING");

        HttpResponse<String> secondRetry = retry(revision, "T001");
        assertThat(secondRetry.statusCode()).isEqualTo(409);

        JsonNode effective = json(markEffective(revision, 6, 6, "T001").body());
        assertThat(effective.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishTargetEpoch").asLong()).isEqualTo(6);
    }

    @Test
    @DisplayName("只有 FAILED 可以重试：DRAFT / PENDING / EFFECTIVE / REJECTED 都 409")
    void retryRejectsNonFailedStates() throws Exception {
        String draft = submit("C303", "krp-conv-3", "草稿", "## 草稿\n\n这一稿还没发布。");
        assertThat(retry(draft, "T001").statusCode()).isEqualTo(409);

        String pending = submit("C304", "krp-conv-4", "待生效", "## 待生效\n\n这一稿正在编排。");
        publish(pending, "T001");
        assertThat(retry(pending, "T001").statusCode()).isEqualTo(409);

        String effective = submit("C305", "krp-conv-5", "已生效", "## 已生效\n\n这一稿已生效。");
        publish(effective, "T001");
        markEffective(effective, 7, 7, "T001");
        assertThat(retry(effective, "T001").statusCode()).isEqualTo(409);

        String rejected = submit("C306", "krp-conv-6", "被驳回", "## 被驳回\n\n这一稿被驳回。");
        assertThat(send("POST", "/api/knowledge/revisions/" + rejected + "/reject", "T001", null)
                .statusCode()).isEqualTo(200);
        assertThat(retry(rejected, "T001").statusCode()).isEqualTo(409);
    }

    @Test
    @DisplayName("FAILED 审计 detail 含长错误原文也落得进 VARCHAR(255)，且前缀口径不变")
    void longFailureErrorStillLandsInAuditDetailColumn() throws Exception {
        String revision = submit("C309", "krp-conv-9", "长错误", "## 长错误\n\n这一稿用来钉审计 detail 的列宽。");
        publish(revision, "T001");
        String longError = "ES PUT /policy_rules/_doc/x -> 403 cluster_block_exception: "
                + "index [policy_rules] blocked by: [FORBIDDEN/8/index write (api)]; ".repeat(6);

        JsonNode failed = json(markFailed(revision, 9, 8, longError, "T001").body());
        assertThat(failed.path("publishState").asText()).isEqualTo("FAILED");

        JsonNode event = rowsFor(audit("KNOWLEDGE_REVISION_PUBLISH_FAILED", "T001"), revision).get(0);
        String detail = event.path("detail").asText();
        assertThat(detail).hasSizeLessThanOrEqualTo(255)
                .contains("targetEpoch=9")
                .contains("kbEpoch=8")
                .contains("result=FAILED");
    }

    @Test
    @DisplayName("B19-SP / AC4·D1：admin 拉取口返回真实 publishState / publishTargetEpoch（PENDING/FAILED/EFFECTIVE）")
    void adminPullExposesRealPublishState() throws Exception {
        String pendingRev = submit("C310", "krp-conv-10", "待生效条款",
                "## 待生效\n\n这一稿正在编排。");
        publish(pendingRev, "T001");

        String failedRev = submit("C311", "krp-conv-11", "失败条款",
                "## 失败\n\n这一稿发布失败。");
        publish(failedRev, "T001");
        markFailed(failedRev, 5, 4, "ES 索引失败（测试 seam）", "T001");

        String effectiveRev = submit("C312", "krp-conv-12", "已生效条款",
                "## 已生效\n\n这一稿已生效。");
        publish(effectiveRev, "T001");
        markEffective(effectiveRev, 6, 6, "T001");

        JsonNode all = adminRows();
        JsonNode pending = adminRowFor(all, pendingRev);
        assertThat(pending.path("publishState").asText()).isEqualTo("PENDING");
        assertThat(pending.path("publishTargetEpoch").isNull()).isTrue();

        JsonNode failed = adminRowFor(all, failedRev);
        assertThat(failed.path("publishState").asText()).isEqualTo("FAILED");
        assertThat(failed.path("publishTargetEpoch").asLong()).isEqualTo(5);

        JsonNode effective = adminRowFor(all, effectiveRev);
        assertThat(effective.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishTargetEpoch").asLong()).isEqualTo(6);
    }

    @Test
    @DisplayName("跨租户：读、回报、重试都 404（不确认存在）")
    void crossTenantIsNotFound() throws Exception {
        String revision = submit("C307", "krp-conv-7", "本店条款", "## 条款\n\n只属于 T001。");
        publish(revision, "T001");

        assertThat(send("GET", "/api/knowledge/revisions/" + revision, "T002", null).statusCode())
                .isEqualTo(404);
        assertThat(retry(revision, "T002").statusCode()).isEqualTo(404);
        assertThat(markEffective(revision, 5, 5, "T002").statusCode()).isEqualTo(404);
        assertThat(markFailed(revision, 5, 4, "x", "T002").statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("未发布（DRAFT）不能回报生效 / 失败：409")
    void cannotReportOnDraft() throws Exception {
        String revision = submit("C308", "krp-conv-8", "未发布", "## 草稿\n\n还没发布。");

        assertThat(markEffective(revision, 5, 5, "T001").statusCode()).isEqualTo(409);
        assertThat(markFailed(revision, 5, 4, "x", "T001").statusCode()).isEqualTo(409);
    }

    // ---- helpers -------------------------------------------------------------

    private String submit(String customer, String conversation, String title, String body) throws Exception {
        String feedback = createAndReview(customer, conversation);
        HttpResponse<String> response = send("POST", "/api/feedback/" + feedback + "/revision", "T001",
                JSON.writeValueAsString(new LinkedHashMap<String, Object>() {{
                    put("title", title);
                    put("body", body);
                    put("intent", "POLICY_RETURN");
                    put("domain", "ECOMMERCE");
                    put("scope", "SHOP");
                }}));
        return idOf(response.body());
    }

    private String createAndReview(String customer, String conversation) throws Exception {
        HttpResponse<String> created = send("POST", "/api/feedback", "T001",
                JSON.writeValueAsString(new LinkedHashMap<String, Object>() {{
                    put("customerId", customer);
                    put("conversationId", conversation);
                    put("verdict", "DOWN");
                    put("ruleIds", List.of("POLICY-RETURN-01"));
                }}));
        String id = idOf(created.body());
        send("PATCH", "/api/feedback/" + id + "/review", "T001", "{\"status\":\"REVIEWED\"}");
        return id;
    }

    private HttpResponse<String> publish(String id, String tenant) throws Exception {
        return send("POST", "/api/knowledge/revisions/" + id + "/publish", tenant, null);
    }

    private HttpResponse<String> retry(String id, String tenant) throws Exception {
        return send("POST", "/api/knowledge/revisions/" + id + "/retry", tenant, null);
    }

    private HttpResponse<String> markEffective(String id, long target, long kbEpoch, String tenant) throws Exception {
        return send("POST", "/api/knowledge/revisions/" + id + "/effective", tenant,
                JSON.writeValueAsString(Map.of("targetEpoch", target, "kbEpoch", kbEpoch)));
    }

    private HttpResponse<String> markFailed(String id, long target, long kbEpoch, String error,
                                            String tenant) throws Exception {
        return send("POST", "/api/knowledge/revisions/" + id + "/failed", tenant,
                JSON.writeValueAsString(Map.of("targetEpoch", target, "kbEpoch", kbEpoch, "error", error)));
    }

    private JsonNode getOne(String id, String tenant) throws Exception {
        return json(send("GET", "/api/knowledge/revisions/" + id, tenant, null).body());
    }

    private JsonNode audit(String action, String tenant) throws Exception {
        return json(send("GET", "/api/audit?action=" + action + "&limit=200", tenant, null).body());
    }

    private JsonNode adminRows() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/admin/knowledge/revisions"))
                .header("X-Internal-Token", TOKEN)
                .GET()
                .build();
        return JSON.readTree(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body());
    }

    private static JsonNode adminRowFor(JsonNode rows, String id) {
        for (JsonNode row : rows) {
            if (id.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("admin 拉取口响应中没有 id=" + id + "，rows=" + rows);
    }

    private static List<JsonNode> rowsFor(JsonNode rows, String revisionId) {
        List<JsonNode> matched = new ArrayList<>();
        rows.forEach(row -> {
            if (revisionId.equals(row.path("objectId").asText())) {
                matched.add(row);
            }
        });
        return matched;
    }

    private HttpResponse<String> send(String method, String path, String tenant, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("X-Internal-Token", TOKEN)
                .header("X-Tenant-Id", tenant)
                .header("X-Actor", "agent-1")
                .header("X-Actor-Authenticated", "true");
        if (body != null) {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> response = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 500) {
            throw new AssertionError("下游 5xx：" + method + " " + path + " → " + response.statusCode()
                    + "，原文：" + response.body());
        }
        return response;
    }

    private static String idOf(String row) throws Exception {
        String id = json(row).path("id").asText(null);
        if (id == null || id.isBlank()) {
            throw new AssertionError("响应没有 id 字段，原文：" + row);
        }
        return id;
    }

    private static JsonNode json(String body) throws JsonProcessingException {
        return JSON.readTree(body);
    }
}

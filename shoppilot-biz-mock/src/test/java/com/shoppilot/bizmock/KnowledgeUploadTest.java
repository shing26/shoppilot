package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AC-KB-1：批次复用 knowledge_revisions 的整批事务状态机、跨租户不可见、ingest 投影和
 * 单条修订接口保护。全程走真实 Spring MVC + H2 + 内部鉴权过滤器，不 mock 服务层。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:kb-upload;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=10",
        "shoppilot.bizmock.seed.customers=5",
        "shoppilot.bizmock.internal-token=test-internal"
})
class KnowledgeUploadTest {

    private static final String TOKEN = "test-internal";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @TestConfiguration
    static class InMemoryAuditWiring {
        @Bean
        @Primary
        AuditChannel auditChannel() {
            return new InMemoryAuditChannel();
        }
    }

    @Test
    @DisplayName("整批生命周期：创建→PENDING→EFFECTIVE→ROLLING_BACK→ROLLED_BACK，ingest 只按状态投影")
    void batchLifecycleAndIngestProjection() throws Exception {
        JsonNode created = json(createBatch("T001", "faq-lifecycle.md").body());
        String batchId = created.path("batchId").asText();
        String feedbackId = "kbup:" + batchId;
        assertThat(created.path("state").asText()).isEqualTo("DRAFT");
        assertThat(created.path("entryCount").asInt()).isEqualTo(2);
        assertThat(rows(created.path("entries"))).hasSize(2)
                .allMatch(row -> "SHOP".equals(row.path("scope").asText()));
        assertThat(jdbc.queryForObject(
                "select count(*) from knowledge_revisions where feedback_id = ? and tenant_id = 'T001'",
                Integer.class, feedbackId)).isEqualTo(2);
        assertThat(feedbackId.length()).isLessThanOrEqualTo(40);

        JsonNode published = json(send("POST", "/api/knowledge/uploads/" + batchId + "/publish",
                "T001", null).body());
        assertThat(published.path("state").asText()).isEqualTo("PENDING");
        assertThat(published.path("publishState").asText()).isEqualTo("PENDING");

        HttpResponse<String> duplicate = send("POST", "/api/knowledge/uploads/" + batchId + "/publish",
                "T001", null);
        assertThat(duplicate.statusCode()).isEqualTo(409);
        assertThat(json(duplicate.body()).path("error").asText()).isEqualTo("upload.publish.in_progress");

        JsonNode pendingIngest = rowInIngest(batchId);
        assertThat(pendingIngest.path("publishState").asText()).isEqualTo("PENDING");

        JsonNode effective = json(send("POST", "/api/knowledge/uploads/" + batchId + "/effective",
                "T001", Map.of("targetEpoch", 5, "kbEpoch", 5)).body());
        assertThat(effective.path("state").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishTargetEpoch").asLong()).isEqualTo(5);

        JsonNode effectiveIngest = rowInIngest(batchId);
        assertThat(effectiveIngest.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(effectiveIngest.path("tenantId").asText()).isEqualTo("T001");
        assertThat(effectiveIngest.path("scope").asText()).isEqualTo("SHOP");

        JsonNode list = json(send("GET", "/api/knowledge/uploads", "T001", null).body());
        assertThat(rows(list)).anyMatch(row -> batchId.equals(row.path("batchId").asText())
                && "EFFECTIVE".equals(row.path("state").asText()));
        JsonNode normalRevisions = json(send("GET", "/api/knowledge/revisions", "T001", null).body());
        assertThat(rows(normalRevisions)).noneMatch(row -> row.path("feedbackId").asText().startsWith("kbup:"));

        String rowId = created.path("entries").get(0).path("id").asText();
        assertThat(send("POST", "/api/knowledge/revisions/" + rowId + "/publish", "T001", null)
                .statusCode()).isEqualTo(409);
        assertThat(send("POST", "/api/knowledge/revisions/" + rowId + "/retry", "T001", null)
                .statusCode()).isEqualTo(409);
        assertThat(send("POST", "/api/knowledge/revisions/" + rowId + "/reject", "T001", null)
                .statusCode()).isEqualTo(409);

        JsonNode rolling = json(send("POST", "/api/knowledge/uploads/" + batchId + "/rollback",
                "T001", null).body());
        assertThat(rolling.path("state").asText()).isEqualTo("ROLLING_BACK");
        assertThat(rowInIngest(batchId).path("publishState").asText()).isEqualTo("ROLLING_BACK");

        JsonNode rolledBack = json(send("POST", "/api/knowledge/uploads/" + batchId + "/rolled-back",
                "T001", Map.of("targetEpoch", 6, "kbEpoch", 6)).body());
        assertThat(rolledBack.path("state").asText()).isEqualTo("ROLLED_BACK");
        assertThat(rows(rolledBack.path("entries"))).allMatch(row ->
                "REJECTED".equals(row.path("status").asText())
                        && "ROLLED_BACK".equals(row.path("publishState").asText()));
        assertThat(findIngestRows(batchId)).isEmpty();
        assertThat(send("POST", "/api/knowledge/uploads/" + batchId + "/rollback", "T001", null)
                .statusCode()).isEqualTo(409);
    }

    @Test
    @DisplayName("失败可重试：FAILED 保留原批次与错误，再次 publish 回 PENDING 后可 EFFECTIVE")
    void failedBatchIsRetryableInPlace() throws Exception {
        String batchId = json(createBatch("T001", "faq-retry.md").body()).path("batchId").asText();
        send("POST", "/api/knowledge/uploads/" + batchId + "/publish", "T001", null);

        JsonNode failed = json(send("POST", "/api/knowledge/uploads/" + batchId + "/failed", "T001",
                Map.of("targetEpoch", 7, "kbEpoch", 6, "error", "ES 写入失败（测试）")).body());
        assertThat(failed.path("state").asText()).isEqualTo("FAILED");
        assertThat(failed.path("publishError").asText()).contains("ES 写入失败");

        JsonNode retried = json(send("POST", "/api/knowledge/uploads/" + batchId + "/publish",
                "T001", null).body());
        assertThat(retried.path("state").asText()).isEqualTo("PENDING");
        JsonNode effective = json(send("POST", "/api/knowledge/uploads/" + batchId + "/effective", "T001",
                Map.of("targetEpoch", 7, "kbEpoch", 7)).body());
        assertThat(effective.path("state").asText()).isEqualTo("EFFECTIVE");
        assertThat(effective.path("publishError").isNull()).isTrue();
    }

    @Test
    @DisplayName("回滚失败：ROLLING_BACK 恢复 EFFECTIVE，保留 publishError 与原目标纪元")
    void rollbackFailureRestoresEffective() throws Exception {
        String batchId = json(createBatch("T001", "faq-rollback-fail.md").body()).path("batchId").asText();
        send("POST", "/api/knowledge/uploads/" + batchId + "/publish", "T001", null);
        send("POST", "/api/knowledge/uploads/" + batchId + "/effective", "T001",
                Map.of("targetEpoch", 8, "kbEpoch", 8));
        JsonNode rolling = json(send("POST", "/api/knowledge/uploads/" + batchId + "/rollback",
                "T001", null).body());
        assertThat(rolling.path("state").asText()).isEqualTo("ROLLING_BACK");

        JsonNode restored = json(send("POST", "/api/knowledge/uploads/" + batchId + "/rollback-failed",
                "T001", Map.of("targetEpoch", 9, "kbEpoch", 8, "error", "Qdrant 写入失败")).body());

        assertThat(restored.path("state").asText()).isEqualTo("EFFECTIVE");
        assertThat(restored.path("publishState").asText()).isEqualTo("EFFECTIVE");
        assertThat(restored.path("publishError").asText()).contains("Qdrant 写入失败");
        assertThat(restored.path("publishTargetEpoch").asLong()).isEqualTo(8);
    }

    @Test
    @DisplayName("跨租户：T002 读/发布/回滚 T001 批次全部 404，列表不含且行数与状态不变")
    void crossTenantCannotSeeOrMutateBatch() throws Exception {
        JsonNode created = json(createBatch("T001", "faq-cross-tenant.md").body());
        String batchId = created.path("batchId").asText();
        int before = batchRowCount("T001");

        HttpResponse<String> get = send("GET", "/api/knowledge/uploads/" + batchId, "T002", null);
        HttpResponse<String> publish = send("POST", "/api/knowledge/uploads/" + batchId + "/publish",
                "T002", null);
        HttpResponse<String> rollback = send("POST", "/api/knowledge/uploads/" + batchId + "/rollback",
                "T002", null);

        assertThat(get.statusCode()).isEqualTo(404);
        assertThat(publish.statusCode()).isEqualTo(404);
        assertThat(rollback.statusCode()).isEqualTo(404);
        assertThat(json(get.body()).path("error").asText()).isEqualTo("upload.not_found");
        assertThat(rows(json(send("GET", "/api/knowledge/uploads", "T002", null).body())))
                .noneMatch(row -> batchId.equals(row.path("batchId").asText()));
        assertThat(batchRowCount("T001")).isEqualTo(before);
        assertThat(json(send("GET", "/api/knowledge/uploads/" + batchId, "T001", null).body())
                .path("state").asText()).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("非法批次形状 400 且零写入；不让半批落库")
    void invalidCreateIsAtomicAndWritesNothing() throws Exception {
        int before = jdbc.queryForObject(
                "select count(*) from knowledge_revisions where feedback_id like 'kbup:%'", Integer.class);

        HttpResponse<String> invalid = send("POST", "/api/knowledge/uploads", "T001",
                Map.of("sourceName", "bad.csv", "format", "CSV", "entries", List.of(
                        Map.of("title", "ok", "body", "ok", "intent", "POLICY_RETURN", "domain", "ECOMMERCE"),
                        Map.of("title", "bad", "body", "bad", "intent", "ACTION_ORDER", "domain", "ECOMMERCE"))));

        assertThat(invalid.statusCode()).isEqualTo(400);
        assertThat(json(invalid.body()).path("error").asText()).isEqualTo("upload.invalid");
        assertThat(jdbc.queryForObject(
                "select count(*) from knowledge_revisions where feedback_id like 'kbup:%'", Integer.class))
                .isEqualTo(before);
    }

    @Test
    @DisplayName("内网令牌与租户头缺失/伪造由过滤器拒绝，端点不泄漏")
    void internalFilterStillRequired() throws Exception {
        HttpRequest noToken = HttpRequest.newBuilder(uri("/api/knowledge/uploads")).GET().build();
        HttpResponse<String> tokenResponse = HTTP.send(noToken, HttpResponse.BodyHandlers.ofString());
        assertThat(tokenResponse.statusCode()).isEqualTo(401);

        HttpRequest noTenant = HttpRequest.newBuilder(uri("/api/knowledge/uploads"))
                .header("X-Internal-Token", TOKEN).GET().build();
        HttpResponse<String> tenantResponse = HTTP.send(noTenant, HttpResponse.BodyHandlers.ofString());
        assertThat(tenantResponse.statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> createBatch(String tenant, String sourceName) throws Exception {
        return send("POST", "/api/knowledge/uploads", tenant, createBody(sourceName));
    }

    private static Map<String, Object> createBody(String sourceName) {
        return Map.of("sourceName", sourceName, "format", "MD", "entries", List.of(
                Map.of("title", "退货上门取件", "body", "## 上门取件\n签收后七天内可预约上门取件。",
                        "intent", "POLICY_RETURN", "domain", "ECOMMERCE"),
                Map.of("title", "运费承担", "body", "## 运费\n退货运费按平台规则承担。",
                        "intent", "POLICY_RETURN", "domain", "ECOMMERCE")));
    }

    private HttpResponse<String> send(String method, String path, String tenant, Object body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("X-Internal-Token", TOKEN)
                .header("X-Actor", "agent-1")
                .header("X-Actor-Authenticated", "true")
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (tenant != null) {
            builder.header("X-Tenant-Id", tenant);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private JsonNode rowInIngest(String batchId) throws Exception {
        JsonNode rows = findIngestRows(batchId);
        assertThat(rows(rows)).hasSize(2);
        return rows.get(0);
    }

    private JsonNode findIngestRows(String batchId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/admin/knowledge/revisions"))
                .header("X-Internal-Token", TOKEN).GET().build();
        JsonNode all = JSON.readTree(HTTP.send(request, HttpResponse.BodyHandlers.ofString()).body());
        List<JsonNode> matching = new ArrayList<>();
        for (JsonNode row : all) {
            if (row.path("feedbackId").asText().equals("kbup:" + batchId)) {
                matching.add(row);
            }
        }
        return JSON.valueToTree(matching);
    }

    private int batchRowCount(String tenant) {
        return jdbc.queryForObject("select count(*) from knowledge_revisions "
                + "where tenant_id = ? and feedback_id like 'kbup:%'", Integer.class, tenant);
    }

    private static List<JsonNode> rows(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).toList();
    }

    private static JsonNode json(String body) throws Exception {
        return JSON.readTree(body);
    }
}

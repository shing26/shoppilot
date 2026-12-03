package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.agentrun.AgentRunService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent Run 留档的 upsert、租户隔离、30 天可见性与清理（SP-2）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "shoppilot.bizmock.seed.orders=10",
        "shoppilot.bizmock.seed.customers=5",
        "shoppilot.bizmock.internal-token=test-internal"
})
class AgentRunPersistenceTest {

    private static final String TOKEN = "test-internal";
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AgentRunService service;

    @Test
    @DisplayName("同一 answerId 重复写是幂等 upsert：只有一行，字段更新，created_at 不刷新")
    void sameAnswerIdIsUpserted() throws Exception {
        String answerId = "run-upsert-1";
        post(answerId, "T001", "C001", "conv-1", "POLICY_RETURN", "V1",
                List.of(Map.of("state", "INTAKE", "elapsedMillis", 0)));
        String firstCreatedAt = jdbc.queryForObject(
                "select created_at from agent_runs where answer_id = ?", String.class, answerId);

        post(answerId, "T001", "C001", "conv-1", "ACTION_ORDER", "V2",
                List.of(Map.of("state", "REPLY", "elapsedMillis", 7)));

        assertThat(jdbc.queryForObject(
                "select count(*) from agent_runs where answer_id = ?", Integer.class, answerId)).isEqualTo(1);
        JsonNode run = get(answerId, "T001", "C002").body();
        assertThat(run.path("intent").asText()).isEqualTo("ACTION_ORDER");
        assertThat(run.path("promptVersion").asText()).isEqualTo("V2");
        assertThat(run.path("trace").get(0).path("state").asText()).isEqualTo("REPLY");
        assertThat(jdbc.queryForObject(
                "select created_at from agent_runs where answer_id = ?", String.class, answerId))
                .isEqualTo(firstCreatedAt);
    }

    @Test
    @DisplayName("租户隔离：A 店写、B 店读一律 404")
    void runsAreTenantScoped() throws Exception {
        String answerId = "run-tenant-1";
        post(answerId, "T001", "C001", "conv-2", "POLICY_RETURN", "V1", List.of());

        assertThat(get(answerId, "T001", "C001").statusCode()).isEqualTo(200);
        RunResponse otherTenant = get(answerId, "T002", "C001");
        assertThat(otherTenant.statusCode()).isEqualTo(404);
        assertThat(otherTenant.body()).isEmpty();
    }

    @Test
    @DisplayName("超过 30 天查询不可见；清理任务删除旧行、保留新行")
    void expiredRunsAreInvisibleAndPurged() throws Exception {
        String oldId = "run-old-1";
        String freshId = "run-fresh-1";
        insertRaw(oldId, "T001", "C001", Instant.now().minus(AgentRunService.RETENTION).minusSeconds(120));
        insertRaw(freshId, "T001", "C001", Instant.now().minusSeconds(60));

        assertThat(get(oldId, "T001", "C001").statusCode()).isEqualTo(404);
        assertThat(get(freshId, "T001", "C001").statusCode()).isEqualTo(200);

        int deleted = service.purgeExpired(Instant.now());
        assertThat(deleted).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select count(*) from agent_runs where answer_id = ?", Integer.class, oldId)).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from agent_runs where answer_id = ?", Integer.class, freshId)).isEqualTo(1);
    }

    @Test
    @DisplayName("V14 在 H2 建出 agent_runs、两条索引与全部列")
    void migrationCreatesAgentRunSchema() {
        List<String> columns = jdbc.queryForList(
                "select lower(column_name) from information_schema.columns"
                        + " where table_schema = 'PUBLIC' and table_name = 'AGENT_RUNS' order by ordinal_position",
                String.class);
        assertThat(columns).contains("answer_id", "tenant_id", "customer_id", "conversation_id",
                "intent", "fallback_reason", "cache_layer", "degraded", "prompt_version",
                "trace_json", "plan_json", "citations_json", "created_at");
        List<String> indexes = jdbc.queryForList(
                "select lower(index_name) from information_schema.indexes"
                        + " where table_schema = 'PUBLIC' and lower(table_name) = 'agent_runs'",
                String.class);
        assertThat(indexes).contains("idx_agent_runs_owner_time", "idx_agent_runs_created");
    }

    @Test
    @DisplayName("存储边界白名单：工具入参、检索片段、prompt 与模型输出都不落库")
    void storageWhitelistDropsSensitivePayloads() throws Exception {
        String answerId = "run-whitelist-1";
        Map<String, Object> traceStep = new LinkedHashMap<>();
        traceStep.put("state", "TOOL_EXEC");
        traceStep.put("elapsedMillis", 5);
        traceStep.put("detail", "SECRET-ORDER-90001");
        traceStep.put("arguments", Map.of("address", "SECRET-ADDRESS"));
        traceStep.put("prompt", "SECRET-PROMPT");
        traceStep.put("modelOutput", "这是模型原始输出");

        Map<String, Object> planStep = new LinkedHashMap<>();
        planStep.put("tool", "queryOrderDetail");
        planStep.put("status", "OK");
        planStep.put("latencyMillis", 3);
        planStep.put("attempt", 1);
        planStep.put("reflection", false);
        planStep.put("arguments", Map.of("orderNo", "SECRET-ORDER-90001"));

        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("ruleId", "R-1");
        citation.put("heading", "标题");
        citation.put("doc", "出处");
        citation.put("snippet", "SECRET-RETRIEVAL");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answerId", answerId);
        body.put("customerId", "C001");
        body.put("conversationId", "conv-whitelist");
        body.put("degraded", false);
        body.put("trace", List.of(traceStep));
        body.put("plan", List.of(planStep));
        body.put("citations", List.of(citation));
        postBody(body, "T001", "C001");

        String trace = jdbc.queryForObject(
                "select trace_json from agent_runs where answer_id = ?", String.class, answerId);
        String plan = jdbc.queryForObject(
                "select plan_json from agent_runs where answer_id = ?", String.class, answerId);
        String citations = jdbc.queryForObject(
                "select citations_json from agent_runs where answer_id = ?", String.class, answerId);
        assertThat(trace).contains("TOOL_EXEC").doesNotContain(
                "SECRET-ORDER-90001", "SECRET-ADDRESS", "SECRET-PROMPT", "这是模型原始输出",
                "detail", "arguments", "prompt", "modelOutput");
        assertThat(plan).contains("queryOrderDetail").doesNotContain(
                "SECRET-ORDER-90001", "arguments");
        assertThat(citations).contains("R-1", "标题", "出处").doesNotContain("SECRET-RETRIEVAL", "snippet");
    }

    private void insertRaw(String answerId, String tenantId, String customerId, Instant createdAt) {
        jdbc.update("insert into agent_runs (answer_id, tenant_id, customer_id, conversation_id,"
                        + " intent, fallback_reason, cache_layer, degraded, prompt_version,"
                        + " trace_json, plan_json, citations_json, created_at)"
                        + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                answerId, tenantId, customerId, "conv-old", "POLICY_RETURN", null, "NONE",
                false, "V1", "[]", "[]", "[]", Timestamp.from(createdAt));
    }

    private HttpResponse<String> post(String answerId, String tenantId, String customerId,
                                      String conversationId, String intent, String promptVersion,
                                      List<Map<String, Object>> trace) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("answerId", answerId);
        body.put("customerId", customerId);
        body.put("conversationId", conversationId);
        body.put("intent", intent);
        body.put("fallbackReason", null);
        body.put("cacheLayer", "NONE");
        body.put("degraded", false);
        body.put("promptVersion", promptVersion);
        body.put("trace", trace);
        body.put("plan", List.of(Map.of("tool", "queryOrderDetail", "status", "OK",
                "latencyMillis", 12L, "attempt", 1, "reflection", false)));
        body.put("citations", List.of(Map.of("ruleId", "POLICY-RETURN-01",
                "heading", "七天无理由", "doc", "退货政策")));
        return postBody(body, tenantId, customerId);
    }

    private HttpResponse<String> postBody(Map<String, Object> body, String tenantId, String customerId)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/agent-runs"))
                .header("X-Internal-Token", TOKEN)
                .header("X-Tenant-Id", tenantId)
                .header("X-Customer-Id", customerId)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        JSON.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return response;
    }

    private RunResponse get(String answerId, String tenantId, String customerId) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/agent-runs/" + answerId))
                .header("X-Internal-Token", TOKEN)
                .header("X-Tenant-Id", tenantId)
                .header("X-Customer-Id", customerId)
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new RunResponse(response.statusCode(), response.body());
    }

    private record RunResponse(int statusCode, String rawBody) {
        JsonNode body() throws Exception {
            return JSON.readTree(rawBody);
        }
    }
}

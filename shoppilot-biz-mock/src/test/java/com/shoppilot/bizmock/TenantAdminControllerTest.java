package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.tenant.ActorContext;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** B15-SP：租户目录与写端点的 HTTP 契约（含 400/409/502 错误口径）。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:tenantadminctrl;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1",
        "shoppilot.bizmock.internal-token=test-internal"
})
class TenantAdminControllerTest {

    private static final String TOKEN = "test-internal";
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() { return new InMemoryAuditChannel(); }
    }

    @AfterEach
    void clear() { TenantContextHolder.clear(); ActorContext.clear(); }

    @Test
    void catalogAndStatusFlowOverHttp() throws Exception {
        jdbc.update("delete from users where tenant_id like 'T79%'");
        jdbc.update("delete from tenants where id like 'T79%'");

        HttpHeaders h = headers();
        h.set("X-Actor", "ctrl-operator");
        h.set("X-Actor-Authenticated", "true");
        var created = post("/api/admin/tenants", Map.of(
                "tenantId", "T793", "name", "HTTP 店", "domain", "ECOMMERCE",
                "rateLimitQps", 100, "adminUsername", "admin793"), h);
        assertThat(created.status()).isEqualTo(201);
        JsonNode body = JSON.readTree(created.body());
        assertThat(body.path("status").asText()).isEqualTo("DRAFT");
        assertThat(body.path("activation").path("code").asText()).isNotBlank();

        // 目录初审只返回 ACTIVE；DRAFT 不在公共目录
        var catalog = get("/api/admin/tenants/catalog", headers());
        assertThat(catalog.status()).isEqualTo(200);
        assertThat(JSON.readTree(catalog.body()).toString()).doesNotContain("T793");

        // 重复建店 409
        var dup = post("/api/admin/tenants", Map.of(
                "tenantId", "T793", "name", "dup", "domain", "ECOMMERCE",
                "rateLimitQps", 100, "adminUsername", "adminx"), h);
        assertThat(dup.status()).isEqualTo(409);

        // 非法域名 400
        var bad = post("/api/admin/tenants", Map.of(
                "tenantId", "T794", "name", "bad", "domain", "UNKNOWN",
                "rateLimitQps", 100, "adminUsername", "adminx"), h);
        assertThat(bad.status()).isEqualTo(400);

        // 启用后目录可见
        var enabled = post("/api/admin/tenants/T793/status", Map.of("status", "ACTIVE"), h);
        assertThat(enabled.status()).isEqualTo(200);
        catalog = get("/api/admin/tenants/catalog", headers());
        assertThat(JSON.readTree(catalog.body()).toString()).contains("T793");
    }

    @Test
    void writeWithoutNamedActorIsRejected() throws Exception {
        // 平台写必须具名且 authenticated=true；缺头时必须失败，不能静默以 SYSTEM 写入。
        var created = post("/api/admin/tenants", Map.of(
                "tenantId", "T795", "name", "匿名写", "domain", "ECOMMERCE",
                "rateLimitQps", 100, "adminUsername", "admin795"), headers());
        assertThat(created.status()).isEqualTo(500);
    }

    private HttpHeaders headers() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Internal-Token", TOKEN);
        return h;
    }

    private record Resp(int status, String body) {}

    private Resp post(String path, Object body, HttpHeaders headers) throws Exception {
        var json = JSON.writeValueAsString(body);
        var builder = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(java.time.Duration.ofSeconds(30))
                .header("Content-Type", "application/json;charset=UTF-8")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(json));
        headers.forEach((k, vs) -> vs.forEach(v -> builder.header(k, v)));
        var res = java.net.http.HttpClient.newHttpClient().send(builder.build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        return new Resp(res.statusCode(), res.body());
    }

    private Resp get(String path, HttpHeaders headers) throws Exception {
        var builder = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(java.time.Duration.ofSeconds(30)).GET();
        headers.forEach((k, vs) -> vs.forEach(v -> builder.header(k, v)));
        var res = java.net.http.HttpClient.newHttpClient().send(builder.build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        return new Resp(res.statusCode(), res.body());
    }
}

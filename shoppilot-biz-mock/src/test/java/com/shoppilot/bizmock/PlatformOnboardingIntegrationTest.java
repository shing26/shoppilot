package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.audit.AuditChannel;
import com.shoppilot.bizmock.audit.InMemoryAuditChannel;
import com.shoppilot.bizmock.audit.AuditService;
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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B15-SP 端到端：bootstrap → login → 建店(DRAFT) → 邀请激活 → 登录 → 启用 → 建坐席。
 * 走真实 HTTP（租户/操作人上下文由 InternalAuthFilter 从可信头部装填）。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:onboarding;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=1", "shoppilot.bizmock.seed.customers=1",
        "shoppilot.bizmock.internal-token=test-internal"
})
class PlatformOnboardingIntegrationTest {

    private static final String TOKEN = "test-internal";
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuditService auditService;

    @TestConfiguration
    static class StubAuditChannel {
        @Bean @Primary AuditChannel auditChannel() { return new InMemoryAuditChannel(); }
    }

    @AfterEach
    void clear() { TenantContextHolder.clear(); ActorContext.clear(); }

    @Test
    void fullChain() throws Exception {
        // 1. bootstrap
        ResponseEntity<String> boot = post("/api/platform-bootstrap",
                JSON.writeValueAsString(Map.of("username", "op", "password", "op-pass-1", "displayName", "运营")),
                platformHeaders());
        assertThat(boot.getStatusCode().value()).isEqualTo(201);
        JsonNode op = JSON.readTree(boot.getBody());
        String opId = op.path("id").asText();

        // 2. 平台 login
        ResponseEntity<String> login = post("/api/platform/auth/login",
                JSON.writeValueAsString(Map.of("username", "op", "password", "op-pass-1")), platformHeaders());
        assertThat(login.getStatusCode().value()).isEqualTo(200);

        // 3. 建店（具名 operator）
        HttpHeaders h = platformHeaders();
        h.set("X-Actor", "op");
        h.set("X-Actor-Authenticated", "true");
        ResponseEntity<String> created = post("/api/admin/tenants",
                JSON.writeValueAsString(Map.of("tenantId", "T790", "name", "端到端店", "domain", "ECOMMERCE",
                        "rateLimitQps", 200, "adminUsername", "admin", "adminDisplayName", "首管理员")), h);
        assertThat(created.getStatusCode().value()).isEqualTo(201);
        JsonNode tenant = JSON.readTree(created.getBody());
        assertThat(tenant.path("status").asText()).isEqualTo("DRAFT");
        String code = tenant.path("activation").path("code").asText();
        assertThat(code).isNotBlank();

        // 4. 邀请激活（激活走 identity 端点，需租户头）
        HttpHeaders tenantHeaders = tenantHeaders("T790");
        ResponseEntity<String> act = post("/api/identity/activate",
                JSON.writeValueAsString(Map.of("tenantId", "T790", "username", "admin", "code", code,
                        "newPassword", "admin-pass-1")), tenantHeaders);
        assertThat(act.getStatusCode().value()).isEqualTo(200);

        // 4b. AC6 真实 HTTP：建坐席 201 必须含一次性邀请码，且该码可直接激活（不走重发）。
        HttpHeaders staffHeaders = tenantHeaders("T790");
        staffHeaders.set("X-Actor", "admin1");
        staffHeaders.set("X-Actor-Authenticated", "true");
        ResponseEntity<String> staffCreated = post("/api/identity/accounts",
                JSON.writeValueAsString(Map.of("username", "agent1", "displayName", "坐席甲")), staffHeaders);
        assertThat(staffCreated.getStatusCode().value()).isEqualTo(201);
        JsonNode staff = JSON.readTree(staffCreated.getBody());
        assertThat(staff.path("accountId").asText()).isNotBlank();
        assertThat(staff.path("role").asText()).isEqualTo("AGENT");
        assertThat(staff.path("pendingActivation").asBoolean()).isTrue();
        assertThat(staff.path("code").asText()).isNotBlank();
        assertThat(staff.path("expiresAt").asText()).isNotBlank();
        ResponseEntity<String> staffActivated = post("/api/identity/activate",
                JSON.writeValueAsString(Map.of("tenantId", "T790", "username", "agent1",
                        "code", staff.path("code").asText(), "newPassword", "agent-pass-1")),
                tenantHeaders("T790"));
        assertThat(staffActivated.getStatusCode().value()).isEqualTo(200);

        // 5. 启用后目录可见
        ResponseEntity<String> status = post("/api/admin/tenants/T790/status",
                JSON.writeValueAsString(Map.of("status", "ACTIVE")), h);
        assertThat(status.getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> catalog = get("/api/admin/tenants/catalog", platformHeaders());
        assertThat(JSON.readTree(catalog.getBody()).toString()).contains("T790");

        // 内存通道里的事件需先被消费端落到表里（与 Redis 流相同的惰性消费语义）；
        // drain 的 REQUIRES_NEW 写入按当前上下文绑定 @TenantId 会话，所以先置目标租户。
        TenantContextHolder.set("T790", null);
        try {
            auditService.drain();
        } finally {
            TenantContextHolder.clear();
        }

        // 平台审计账本有具名事件
        Long platformEvents = jdbc.queryForObject("select count(*) from platform_audit_event where actor='op' and actor_authenticated=true", Long.class);
        assertThat(platformEvents).isGreaterThanOrEqualTo(2);
        Long tenantEvents = jdbc.queryForObject("select count(*) from audit_event where tenant_id='T790' and actor='op' and actor_authenticated=true", Long.class);
        assertThat(tenantEvents).isGreaterThanOrEqualTo(2);
    }

    private HttpHeaders platformHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Internal-Token", TOKEN);
        return headers;
    }

    private HttpHeaders tenantHeaders(String tenantId) {
        HttpHeaders headers = platformHeaders();
        headers.set("X-Tenant-Id", tenantId);
        return headers;
    }

    private ResponseEntity<String> post(String path, String body, HttpHeaders headers) {
        try {
            var builder = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(java.time.Duration.ofSeconds(30))
                    .header("Content-Type", "application/json;charset=UTF-8")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body));
            headers.forEach((k, vs) -> vs.forEach(v -> builder.header(k, v)));
            var resp = java.net.http.HttpClient.newHttpClient()
                    .send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(resp.statusCode()).body(resp.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private ResponseEntity<String> get(String path, HttpHeaders headers) {
        try {
            var builder = java.net.http.HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .timeout(java.time.Duration.ofSeconds(30)).GET();
            headers.forEach((k, vs) -> vs.forEach(v -> builder.header(k, v)));
            var resp = java.net.http.HttpClient.newHttpClient().send(builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            return ResponseEntity.status(resp.statusCode()).body(resp.body());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退款运营只读聚合（S-P1 / 票 246，契约 §3.1/§3.2）。
 *
 * <p>走真实 HTTP：租户隔离来自 Header → {@code TenantContextHolder}，跳过 HTTP 等于把要验的
 * 隔离当成前提用掉。独立 H2，避免把同包其它审核用例改过的订单池当成本类的初始状态。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:refund-operations;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=120",
        "shoppilot.bizmock.seed.customers=10",
        "shoppilot.bizmock.internal-token=test-internal"
})
class RefundOperationsTest {

    private static final String TOKEN = "test-internal";
    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    @DisplayName("放行与驳回都进漏斗、时延有样本、审计完整，最近事件带已认证 actor")
    void aggregatesApprovedAndRejectedRefunds() throws Exception {
        RefundTarget approvedTarget = findRefundableOrder();
        long approvedId = apply(approvedTarget, "ops-approve-" + System.nanoTime());
        review(approvedTarget.tenantId(), approvedId, "APPROVE");

        RefundTarget rejectedTarget = findRefundableOrder();
        long rejectedId = apply(rejectedTarget, "ops-reject-" + System.nanoTime());
        review(rejectedTarget.tenantId(), rejectedId, "REJECT");

        JsonNode view = operations(approvedTarget.tenantId(), 7, 20);
        JsonNode funnel = view.path("funnel");
        assertThat(funnel.path("proposed").asLong())
                .isEqualTo(funnel.path("released").asLong()
                        + funnel.path("rejected").asLong()
                        + funnel.path("pending").asLong());
        assertThat(funnel.path("released").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(funnel.path("rejected").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(view.path("pendingTotal").asLong()).isGreaterThanOrEqualTo(funnel.path("pending").asLong());

        JsonNode review = view.path("review");
        assertThat(review.path("reviewed").asLong()).isGreaterThanOrEqualTo(2);
        assertThat(review.path("averageSeconds").isNull()).isFalse();
        assertThat(review.path("averageSeconds").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(review.path("complete").asLong()).isEqualTo(review.path("reviewed").asLong());
        assertThat(review.path("missing").asLong()).isZero();

        List<String> actions = new java.util.ArrayList<>();
        List<String> refundIds = new java.util.ArrayList<>();
        view.path("recentEvents").forEach(event -> {
            actions.add(event.path("action").asText());
            refundIds.add(event.path("refundId").asText());
            assertThat(event.path("actorAuthenticated").asBoolean()).isTrue();
        });
        assertThat(actions).contains("REFUND_APPROVED", "REFUND_REJECTED");
        assertThat(refundIds).contains(String.valueOf(approvedId), String.valueOf(rejectedId));
    }

    @Test
    @DisplayName("缺审计事件时 completeness 下降并点名 refundId（完整性不是恒真）")
    void missingAuditEventIsReported() throws Exception {
        RefundTarget target = findRefundableOrder();
        long refundId = apply(target, "ops-missing-" + System.nanoTime());
        review(target.tenantId(), refundId, "APPROVE");

        // 先读一次触发既有惰性收流，确保事件已在表里，再删掉它。
        operations(target.tenantId(), 7, 20);
        jdbc.update("delete from audit_event where object_id = ? and tenant_id = ?",
                String.valueOf(refundId), target.tenantId());

        JsonNode review = operations(target.tenantId(), 7, 20).path("review");
        assertThat(review.path("reviewed").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(review.path("missing").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(review.path("missingRefundIds").toString()).contains(String.valueOf(refundId));
        assertThat(review.path("complete").asLong()).isLessThan(review.path("reviewed").asLong());
    }

    @Test
    @DisplayName("跨租户读不到别店的退款与审计")
    void operationsAreTenantScoped() throws Exception {
        RefundTarget target = findRefundableOrder();
        long refundId = apply(target, "ops-tenant-" + System.nanoTime());
        review(target.tenantId(), refundId, "REJECT");

        JsonNode other = operations("T999", 7, 20);
        assertThat(other.path("pendingTotal").asLong()).isZero();
        assertThat(other.path("funnel").path("proposed").asLong()).isZero();
        assertThat(other.path("review").path("reviewed").asLong()).isZero();
        assertThat(other.path("recentEvents")).isEmpty();
    }

    @Test
    @DisplayName("窗口与审计条数越界时夹到 1..30 / 1..20，不返回 400")
    void clampsWindowAndAuditLimit() throws Exception {
        JsonNode low = operations("T001", -5, -5);
        assertThat(low.path("windowDays").asInt()).isEqualTo(1);
        assertThat(low.path("recentEvents").size()).isLessThanOrEqualTo(1);

        JsonNode high = operations("T001", 999, 999);
        assertThat(high.path("windowDays").asInt()).isEqualTo(30);
        assertThat(high.path("recentEvents").size()).isLessThanOrEqualTo(20);
    }

    @Test
    @DisplayName("只读端点：POST 同路径返回 405")
    void writeMethodIsNotAllowed() {
        ResponseEntity<String> response = rest.exchange("/api/refunds/operations", HttpMethod.POST,
                new HttpEntity<>("{}", headers("T001")), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(405);
    }

    private JsonNode operations(String tenantId, int days, int auditLimit) throws Exception {
        ResponseEntity<String> response = rest.exchange(
                "/api/refunds/operations?days=" + days + "&auditLimit=" + auditLimit, HttpMethod.GET,
                new HttpEntity<>(headers(tenantId)), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        return JSON.readTree(response.getBody());
    }

    private long apply(RefundTarget target, String token) throws Exception {
        ResponseEntity<String> response = rest.exchange("/api/tools/applyRefund", HttpMethod.POST,
                new HttpEntity<>("{\"orderNo\":\"" + target.orderNo() + "\"}",
                        headers(target.tenantId(), target.customerId(), token)),
                String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        JsonNode body = JSON.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        return body.path("payload").path("refundId").asLong();
    }

    private void review(String tenantId, long refundId, String decision) {
        // SEC-A1：审核人必须与提交人（apply 夹具里的 agent-001）不同，否则会被 maker-checker 403
        HttpHeaders reviewHeaders = headers(tenantId);
        reviewHeaders.set("X-Actor", "reviewer-001");
        ResponseEntity<String> response = rest.exchange("/api/refunds/" + refundId + "/review", HttpMethod.POST,
                new HttpEntity<>("{\"decision\":\"" + decision + "\"}", reviewHeaders), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
    }

    private HttpHeaders headers(String tenantId) {
        return headers(tenantId, null, null);
    }

    private HttpHeaders headers(String tenantId, String customerId, String idempotencyToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Internal-Token", TOKEN);
        headers.set("X-Tenant-Id", tenantId);
        headers.set("X-Actor", "agent-001");
        headers.set("X-Actor-Authenticated", "true");
        if (customerId != null) {
            headers.set("X-Customer-Id", customerId);
        }
        if (idempotencyToken != null) {
            headers.set("Idempotency-Token", idempotencyToken);
        }
        return headers;
    }

    private RefundTarget findRefundableOrder() {
        List<RefundTarget> found = jdbc.query(
                "select id, tenant_id, customer_id from orders"
                        + " where status in ('PAID','SHIPPED','DELIVERED') and created_at > ? limit 5",
                (rs, rowNum) -> new RefundTarget(rs.getString("tenant_id"), rs.getString("id"),
                        rs.getString("customer_id")),
                Instant.now().minusSeconds(6 * 24 * 3600));
        assertThat(found).as("种子数据里应存在可退款订单").isNotEmpty();
        return found.get(0);
    }

    private record RefundTarget(String tenantId, String orderNo, String customerId) {
    }
}

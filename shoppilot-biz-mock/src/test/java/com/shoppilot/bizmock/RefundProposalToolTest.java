package com.shoppilot.bizmock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.bizmock.domain.Order;
import com.shoppilot.bizmock.repo.OrderRepository;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.view.OrderStatus;
import org.junit.jupiter.api.AfterEach;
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

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B23 aftercare 只读工具 HTTP 集成测试：真实 biz-mock service + 内部鉴权 + 租户/买家归属 + 无写库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:b23-aftercare;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
        "shoppilot.bizmock.seed.orders=0",
        "shoppilot.bizmock.seed.customers=5",
        "shoppilot.bizmock.internal-token=test-internal"
})
class RefundProposalToolTest {

    private static final String TOKEN = "test-internal";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger SEQ = new AtomicInteger(8300000);

    @LocalServerPort
    int port;
    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    OrderRepository orderRepository;

    @AfterEach
    void clearTenant() {
        TenantContextHolder.clear();
    }

    @Test
    @DisplayName("checkRefundEligibility：本人可退订单返回结构化资格，响应无原始手机号/详址/身份字段")
    void checkEligibilityReturnsStructuredViewWithoutPii() throws Exception {
        String orderNo = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(2)), Instant.now().minus(Duration.ofDays(2)).plusSeconds(600),
                "13800001234", "文三路 1 号");

        ResponseEntity<String> response = post("/api/tools/checkRefundEligibility", "T001", "C001",
                "{\"orderNo\":\"" + orderNo + "\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("OK");
        JsonNode payload = body.path("payload");
        assertThat(payload.path("eligible").asBoolean()).isTrue();
        assertThat(payload.path("maxRefundableFen").asLong()).isEqualTo(19900L);
        assertThat(payload.path("reasons").isArray()).isTrue();
        assertThat(payload.path("reasons").size()).isZero();
        assertThat(payload.path("ruleVersion").asText()).isNotBlank();
        assertThat(payload.path("deadline").asText()).isNotBlank();
        assertThat(payload.has("tenantId")).isFalse();
        assertThat(payload.has("customerId")).isFalse();
        assertThat(response.getBody()).doesNotContain("13800001234", "文三路 1 号", "receiverPhone",
                "detailAddress", "tenantId", "customerId");
    }

    @Test
    @DisplayName("proposeRefund：可退订单返回只读提案，不写 Refund/outbox、不改订单状态")
    void proposeRefundIsReadOnlyAndReturnsHumanApprovalProposal() throws Exception {
        String orderNo = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(1)), Instant.now().minus(Duration.ofDays(1)).plusSeconds(600),
                "13800001234", "文三路 1 号");

        ResponseEntity<String> response = post("/api/tools/proposeRefund", "T001", "C001",
                "{\"orderNo\":\"" + orderNo + "\"}");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.getBody());
        assertThat(body.path("status").asText()).isEqualTo("OK");
        JsonNode proposal = body.path("payload");
        assertThat(proposal.path("eligible").asBoolean()).isTrue();
        assertThat(proposal.path("amountFen").asLong()).isEqualTo(19900L);
        assertThat(proposal.path("reason").asText()).isNotBlank();
        assertThat(proposal.path("requiresHumanApproval").asBoolean()).isTrue();
        assertThat(proposal.path("policyVersion").asText()).isNotBlank();
        assertThat(proposal.path("nextAction").asText()).contains("人工审核");
        assertThat(proposal.path("disclaimer").asText()).contains("人工审核").contains("支付渠道");
        assertThat(response.getBody()).doesNotContain("13800001234", "文三路 1 号", "receiverPhone",
                "detailAddress", "tenantId", "customerId");

        assertThat(refundCount(orderNo)).isZero();
        assertThat(outboxCount(orderNo)).isZero();
        assertThat(orderStatus(orderNo)).isEqualTo("PAID");
    }

    @Test
    @DisplayName("不合格订单只返回拒绝原因：无金额/提案，不写库")
    void ineligibleOrdersReturnReasonsOnly() throws Exception {
        String createdOrder = createOrder("T001", "C001", OrderStatus.CREATED, 9900L,
                Instant.now().minus(Duration.ofHours(1)), null, "13800001234", "文三路 1 号");
        JsonNode checkCreated = JSON.readTree(post("/api/tools/checkRefundEligibility", "T001", "C001",
                "{\"orderNo\":\"" + createdOrder + "\"}").getBody());
        assertThat(checkCreated.path("status").asText()).isEqualTo("OK");
        assertThat(checkCreated.path("payload").path("eligible").asBoolean()).isFalse();
        assertThat(checkCreated.path("payload").path("maxRefundableFen").isNull()).isTrue();
        assertThat(checkCreated.path("payload").path("reasons").toString()).contains("尚未支付");

        JsonNode proposeCreated = JSON.readTree(post("/api/tools/proposeRefund", "T001", "C001",
                "{\"orderNo\":\"" + createdOrder + "\"}").getBody());
        assertThat(proposeCreated.path("status").asText()).isEqualTo("STATE_NOT_ALLOWED");
        assertThat(proposeCreated.path("payload").isNull()).isTrue();
        assertThat(proposeCreated.path("message").asText()).contains("尚未支付");
        assertThat(refundCount(createdOrder)).isZero();

        String expiredOrder = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(8)),
                Instant.now().minus(Duration.ofDays(8)).plusSeconds(600), "13800001234", "文三路 1 号");
        JsonNode checkExpired = JSON.readTree(post("/api/tools/checkRefundEligibility", "T001", "C001",
                "{\"orderNo\":\"" + expiredOrder + "\"}").getBody());
        assertThat(checkExpired.path("payload").path("eligible").asBoolean()).isFalse();
        assertThat(checkExpired.path("payload").path("reasonCodes").toString()).contains("WINDOW_EXPIRED");
        assertThat(checkExpired.path("payload").path("reasons").toString()).contains("已超过 7 天退款时限");
        assertThat(checkExpired.path("payload").path("maxRefundableFen").isNull()).isTrue();
        JsonNode proposeExpired = JSON.readTree(post("/api/tools/proposeRefund", "T001", "C001",
                "{\"orderNo\":\"" + expiredOrder + "\"}").getBody());
        assertThat(proposeExpired.path("status").asText()).isEqualTo("STATE_NOT_ALLOWED");
        assertThat(proposeExpired.path("payload").isNull()).isTrue();
        assertThat(proposeExpired.path("message").asText()).contains("已超过 7 天退款时限");
        assertThat(refundCount(expiredOrder)).isZero();
    }

    @Test
    @DisplayName("缺支付时间异常数据 fail-closed，不抛 500")
    void missingPaidAtFailsClosed() throws Exception {
        String orderNo = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(1)), null, "13800001234", "文三路 1 号");

        ResponseEntity<String> check = post("/api/tools/checkRefundEligibility", "T001", "C001",
                "{\"orderNo\":\"" + orderNo + "\"}");
        assertThat(check.getStatusCode().value()).isEqualTo(200);
        JsonNode body = JSON.readTree(check.getBody());
        assertThat(body.path("status").asText()).isEqualTo("OK");
        assertThat(body.path("payload").path("eligible").asBoolean()).isFalse();
        assertThat(body.path("payload").path("reasonCodes").toString()).contains("MISSING_PAID_AT");
        assertThat(body.path("payload").path("maxRefundableFen").isNull()).isTrue();

        JsonNode propose = JSON.readTree(post("/api/tools/proposeRefund", "T001", "C001",
                "{\"orderNo\":\"" + orderNo + "\"}").getBody());
        assertThat(propose.path("status").asText()).isEqualTo("STATE_NOT_ALLOWED");
        assertThat(propose.path("payload").isNull()).isTrue();
    }

    @Test
    @DisplayName("跨店/同店他人：与不存在同形 NOT_FOUND，不泄露归属与 PII")
    void crossTenantAndCrossBuyerAreIndistinguishableFromNotFound() throws Exception {
        String orderNo = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(1)), Instant.now().minus(Duration.ofDays(1)).plusSeconds(600),
                "13800001234", "文三路 1 号");

        JsonNode crossTenant = JSON.readTree(post("/api/tools/checkRefundEligibility", "T002", "C200",
                "{\"orderNo\":\"" + orderNo + "\"}").getBody());
        JsonNode nonexistent = JSON.readTree(post("/api/tools/checkRefundEligibility", "T002", "C200",
                "{\"orderNo\":\"777777777\"}").getBody());
        assertThat(crossTenant.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(crossTenant.path("payload").isNull()).isTrue();
        assertThat(crossTenant.path("message").asText()).isEqualTo(nonexistent.path("message").asText());

        JsonNode crossBuyer = JSON.readTree(post("/api/tools/proposeRefund", "T001", "C002",
                "{\"orderNo\":\"" + orderNo + "\"}").getBody());
        assertThat(crossBuyer.path("status").asText()).isEqualTo("NOT_FOUND");
        assertThat(crossBuyer.path("payload").isNull()).isTrue();
        assertThat(crossBuyer.toString()).doesNotContain("13800001234", "文三路 1 号", "T001", "C001");
        assertThat(refundCount(orderNo)).isZero();
    }

    @Test
    @DisplayName("applyRefund 与资格工具共用规则：超窗、非正金额均拒绝且不落库")
    void applyRefundSharesEligibilityPolicy() throws Exception {
        String expiredOrder = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(8)),
                Instant.now().minus(Duration.ofDays(8)).plusSeconds(600), "13800001234", "文三路 1 号");
        JsonNode expired = applyRefund(expiredOrder, "{\"orderNo\":\"" + expiredOrder + "\"}",
                "b23-expired-" + System.nanoTime());
        assertThat(expired.path("status").asText()).isEqualTo("STATE_NOT_ALLOWED");
        assertThat(expired.path("message").asText()).contains("已超过 7 天退款时限");
        assertThat(refundCount(expiredOrder)).isZero();
        assertThat(orderStatus(expiredOrder)).isEqualTo("PAID");

        String freshOrder = createOrder("T001", "C001", OrderStatus.PAID, 19900L,
                Instant.now().minus(Duration.ofDays(1)),
                Instant.now().minus(Duration.ofDays(1)).plusSeconds(600), "13800001234", "文三路 1 号");
        JsonNode zeroAmount = applyRefund(freshOrder,
                "{\"orderNo\":\"" + freshOrder + "\",\"amountFen\":0}", "b23-zero-" + System.nanoTime());
        assertThat(zeroAmount.path("status").asText()).isEqualTo("STATE_NOT_ALLOWED");
        assertThat(zeroAmount.path("message").asText()).contains("退款金额必须大于 0");
        assertThat(refundCount(freshOrder)).isZero();
        assertThat(orderStatus(freshOrder)).isEqualTo("PAID");
    }

    @Test
    @DisplayName("biz-mock 新端点：缺/错内部凭证 401，缺租户头 401")
    void newEndpointsRequireInternalTokenAndTenant() throws Exception {
        // 用 JDK HttpClient：TestRestTemplate 底层 HttpURLConnection 遇 401 会抛 HttpRetryException。
        for (String path : new String[]{"/api/tools/checkRefundEligibility", "/api/tools/proposeRefund"}) {
            String body = "{\"orderNo\":\"90001\"}";

            assertThat(rawPost(path, body, Map.of("X-Tenant-Id", "T001", "X-Customer-Id", "C001")))
                    .as(path + " 缺 token").isEqualTo(401);
            assertThat(rawPost(path, body, Map.of("X-Internal-Token", "wrong-token",
                    "X-Tenant-Id", "T001", "X-Customer-Id", "C001")))
                    .as(path + " 错 token").isEqualTo(401);
            assertThat(rawPost(path, body, Map.of("X-Internal-Token", TOKEN, "X-Customer-Id", "C001")))
                    .as(path + " 缺租户头").isEqualTo(401);
        }
    }

    private int rawPost(String path, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(builder::header);
        return java.net.http.HttpClient.newHttpClient()
                .send(builder.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private String createOrder(String tenantId, String customerId, OrderStatus status, long amountFen,
                               Instant createdAt, Instant paidAt, String phone, String detailAddress) {
        String orderNo = String.valueOf(SEQ.incrementAndGet());
        TenantContextHolder.set(tenantId, customerId);
        try {
            Order order = new Order(orderNo, tenantId, customerId, amountFen, status,
                    "fresh", "生鲜果蔬", createdAt);
            order.setReceiverName("演示买家");
            order.setReceiverPhone(phone);
            order.setProvince("浙江省");
            order.setCity("杭州市");
            order.setDistrict("西湖区");
            order.setDetailAddress(detailAddress);
            order.setServiceFlags(java.util.List.of("FRESH_GUARANTEE"));
            order.setPaidAt(paidAt);
            orderRepository.saveAndFlush(order);
        } finally {
            TenantContextHolder.clear();
        }
        return orderNo;
    }

    private ResponseEntity<String> post(String path, String tenantId, String customerId, String body) {
        return rest.exchange(path, HttpMethod.POST,
                new HttpEntity<>(body, headers(tenantId, customerId, null)), String.class);
    }

    private JsonNode applyRefund(String orderNo, String body, String idempotencyToken) throws Exception {
        ResponseEntity<String> response = rest.exchange("/api/tools/applyRefund", HttpMethod.POST,
                new HttpEntity<>(body, headers("T001", "C001", idempotencyToken)), String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return JSON.readTree(response.getBody());
    }

    private HttpHeaders headers(String tenantId, String customerId, String idempotencyToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Internal-Token", TOKEN);
        headers.set("X-Tenant-Id", tenantId);
        headers.set("X-Customer-Id", customerId);
        if (idempotencyToken != null) {
            headers.set("Idempotency-Token", idempotencyToken);
        }
        return headers;
    }

    private long refundCount(String orderNo) {
        Long count = jdbc.queryForObject("select count(*) from refunds where order_id = ?", Long.class, orderNo);
        return count == null ? 0 : count;
    }

    private long outboxCount(String orderNo) {
        Long count = jdbc.queryForObject("select count(*) from refund_work_item_outbox where order_id = ?",
                Long.class, orderNo);
        return count == null ? 0 : count;
    }

    private String orderStatus(String orderNo) {
        return jdbc.queryForObject("select status from orders where id = ?", String.class, orderNo);
    }
}

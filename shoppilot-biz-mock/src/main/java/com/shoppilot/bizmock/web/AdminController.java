package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.fault.FaultInjector;
import com.shoppilot.bizmock.seed.SeedRunner;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.bizmock.workitem.WorkItemClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 运维端点：故障注入与数据规模核对。 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    private final FaultInjector faultInjector;
    private final SeedRunner seedRunner;
    private final JdbcTemplate jdbcTemplate;
    /** 工单数归工单服务管（ADR 0053「跨域只走 API」），所以这一个数要走 API 问它。 */
    private final WorkItemClient workItemClient;

    public AdminController(FaultInjector faultInjector, SeedRunner seedRunner, JdbcTemplate jdbcTemplate,
                           WorkItemClient workItemClient) {
        this.faultInjector = faultInjector;
        this.seedRunner = seedRunner;
        this.jdbcTemplate = jdbcTemplate;
        this.workItemClient = workItemClient;
    }

    /**
     * 用原生 SQL 统计，刻意绕开 @TenantId 过滤：
     * 平台侧运维需要跨租户总量，业务查询绝不允许走这条路。
     */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("tenants", count("tenants"));
        stats.put("customers", count("customers"));
        stats.put("orders", count("orders"));
        stats.put("logisticsNodes", count("logistics"));
        stats.put("refunds", count("refunds"));
        // 换代指针（round23 票 72）：tickets 表随工单数据搬去了 shoppilot-ticket，这边由 V6 删掉了。
        // **清场日的活体验收抓到的**：这一行曾经还在查它，于是 /api/admin/stats 与
        // /api/admin/demo/reset 一起 500，而 JVM 全绿——JVM 用例从不打这两个运维端点。
        stats.put("tickets", workItemClient.count());
        return stats;
    }

    /**
     * 店铺配额由业务侧持有，网关只读不写。
     *
     * <p>限流配置放在 tenants 表而不是网关 yml，是为了让"改某店配额"是一个业务动作，
     * 不需要改网关配置再重启；网关侧带 60 秒缓存，改动的生效延迟在可接受范围内。
     */
    @GetMapping("/tenants")
    public List<Map<String, Object>> tenants() {
        return jdbcTemplate.queryForList("select id, name, rate_limit_qps from tenants order by id").stream()
                .map(row -> {
                    Map<String, Object> tenant = new LinkedHashMap<>();
                    tenant.put("tenantId", row.get("id"));
                    tenant.put("name", row.get("name"));
                    tenant.put("rateLimitQps", row.get("rate_limit_qps"));
                    return tenant;
                })
                .toList();
    }

    @GetMapping("/fault")
    public Map<String, Object> getFault() {
        Map<String, Object> current = new LinkedHashMap<>();
        current.put("delayMs", faultInjector.getDelayMs());
        current.put("failRate", faultInjector.getFailRate());
        return current;
    }

    @PutMapping("/fault")
    public Map<String, Object> setFault(@RequestBody FaultRequest request) {
        faultInjector.configure(request.delayMs(), request.failRate());
        return getFault();
    }

    @PostMapping("/seed")
    public Map<String, Object> reseed() {
        seedRunner.seedIfEmpty();
        return stats();
    }

    /** 演示复位：把四张固定演示单恢复初始状态，供彩排与验收脚本重复执行。 */
    @PostMapping("/demo/reset")
    public Map<String, Object> resetDemo() {
        seedRunner.resetDemoFixtures();
        return stats();
    }

    /**
     * 评测复位（AC-MEM-1）：演示单复位的同时清掉演示订单的退款工单 outbox，
     * 避免上一用例的异步补偿行污染下一用例的资金写断言。
     */
    @PostMapping("/eval/reset")
    public Map<String, Object> evalReset() {
        clearDemoOutbox();
        seedRunner.resetDemoFixtures();
        clearDemoOutbox();
        return stats();
    }

    /**
     * 评测只读查询：退款工单 outbox 行（含 outbox 状态），可按订单号过滤。
     *
     * <p>租户来自 {@code InternalAuthFilter} 写入的已验签上下文：有租户上下文时强制按
     * {@code tenant_id} 过滤，平台级调用（无租户上下文）才可见全量，绝不因缺省参数跨租户。
     */
    @GetMapping("/eval/refund-outbox")
    public List<Map<String, Object>> evalRefundOutbox(@RequestParam(required = false) String orderNo) {
        String tenantId = TenantContextHolder.tenantIdOrNull();
        String base = "select id, tenant_id, refund_id, order_id, customer_id, status, attempts, "
                + "ticket_id, next_attempt_at, created_at, updated_at from refund_work_item_outbox";
        StringBuilder sql = new StringBuilder(base);
        List<Object> args = new ArrayList<>();
        List<String> conditions = new ArrayList<>();
        if (tenantId != null && !tenantId.isBlank()) {
            conditions.add("tenant_id = ?");
            args.add(tenantId.trim());
        }
        if (orderNo != null && !orderNo.isBlank()) {
            conditions.add("order_id = ?");
            args.add(orderNo.trim());
        }
        if (!conditions.isEmpty()) {
            sql.append(" where ").append(String.join(" and ", conditions));
        }
        sql.append(" order by id");
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), args.toArray());
        return rows.stream().map(row -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", row.get("id"));
            view.put("tenantId", row.get("tenant_id"));
            view.put("refundId", row.get("refund_id"));
            view.put("orderNo", row.get("order_id"));
            view.put("customerId", row.get("customer_id"));
            view.put("status", row.get("status"));
            view.put("attempts", row.get("attempts"));
            view.put("ticketId", row.get("ticket_id"));
            view.put("nextAttemptAt", row.get("next_attempt_at"));
            view.put("createdAt", row.get("created_at"));
            view.put("updatedAt", row.get("updated_at"));
            return view;
        }).toList();
    }

    private void clearDemoOutbox() {
        jdbcTemplate.update("delete from refund_work_item_outbox where order_id in "
                + "('90001','90002','90003','90004','91001','91002')");
    }

    private long count(String table) {
        Long value = jdbcTemplate.queryForObject("select count(*) from " + table, Long.class);
        return value == null ? 0 : value;
    }

    public record FaultRequest(Long delayMs, Double failRate) {
    }
}

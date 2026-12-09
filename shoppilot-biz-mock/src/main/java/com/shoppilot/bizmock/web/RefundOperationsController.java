package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.service.RefundOperationsService;
import com.shoppilot.tool.view.RefundOperationsView;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 退款运营只读聚合（S-P1 / 票 246）。
 *
 * <p>只加 GET；不新增表、不写退款/订单/工单。租户隔离沿用 {@code InternalAuthFilter} +
 * 实体上的 {@code @TenantId}，与 {@code /api/audit} 同一条口径。浏览器不直连本服务，
 * 一律经网关 {@code /api/v1/support/ops/operations/summary}。
 */
@RestController
@RequestMapping("/api/refunds/operations")
public class RefundOperationsController {

    private final RefundOperationsService service;

    public RefundOperationsController(RefundOperationsService service) {
        this.service = service;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public RefundOperationsView operations(@RequestParam(defaultValue = "7") int days,
                                           @RequestParam(defaultValue = "20") int auditLimit) {
        return service.operations(days, auditLimit);
    }
}

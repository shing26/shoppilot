package com.shoppilot.gateway.web;

import com.shoppilot.gateway.aftercare.AftercareProposalService;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmException;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * B23 aftercare 只读退款提案入口。走既有 Bearer AuthFilter；身份只从已验签令牌取，
 * 客户端在 body/query/header 自报 tenantId/customerId 不生效；缺 customerId 直接拒绝，
 * 不继承坐席整店回退。本端点只生成提案，不调用 applyRefund。
 */
@RestController
@RequestMapping("/api/v1/support/aftercare")
public class AftercareProposalController {

    private final AftercareProposalService service;
    private final ApiErrorWriter errors;

    public AftercareProposalController(AftercareProposalService service, ApiErrorWriter errors) {
        this.service = service;
        this.errors = errors;
    }

    @PostMapping("/refund-proposals")
    public ResponseEntity<?> createProposal(@Valid @RequestBody AftercareProposalService.ProposalRequest request) {
        TenantContext.Identity identity = TenantContext.current();
        if (identity.customerId() == null || identity.customerId().isBlank()) {
            return errors.entity(HttpStatus.FORBIDDEN.value(), "role.denied",
                    "该接口需要买家身份，请使用包含买家标识的令牌");
        }
        try {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(service.createProposal(request));
        } catch (LlmException failure) {
            return errors.entity(HttpStatus.SERVICE_UNAVAILABLE.value(), ApiError.DOWNSTREAM_UNREACHABLE,
                    "模型服务暂时不可用，未生成退款提案，请稍后重试");
        }
    }
}

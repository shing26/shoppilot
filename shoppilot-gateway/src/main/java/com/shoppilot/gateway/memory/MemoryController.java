package com.shoppilot.gateway.memory;

import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.identity.UserRole;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 坐席会话记忆视图（AC-MEM-1）：查看摘要/槽位、回读长工具结果检查点、删除摘要。
 *
 * <p>整个面挂在 {@code /api/v1/support/ops/memory} 下，由 {@code OpsAuthorizationInterceptor} 拒绝普通买家；
 * 控制器再做一次坐席/管理员角色校验，防止持有 ops token 的买家令牌绕过角色判定。
 */
@RestController
@RequestMapping("/api/v1/support/ops/memory")
public class MemoryController {

    private final ConversationMemoryService memory;

    public MemoryController(ConversationMemoryService memory) {
        this.memory = memory;
    }

    /** 评测/部署能力探针：200 表示会话记忆模块存在。 */
    @GetMapping("/acmem-capability-probe")
    public ResponseEntity<?> capabilityProbe() {
        if (!staff()) {
            return denied();
        }
        return ResponseEntity.ok(Map.of("supported", true));
    }

    @GetMapping("/{conversation}")
    public ResponseEntity<?> get(@PathVariable String conversation,
                                 @RequestParam(name = "customerId", required = false) String customerId) {
        if (!staff()) {
            return denied();
        }
        if (blank(customerId)) {
            return badRequest("customerId 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        return ResponseEntity.ok(snapshot(memory.getState(identity.tenantId(), customerId, conversation)));
    }

    @GetMapping("/{conversation}/usage")
    public ResponseEntity<?> usage(@PathVariable String conversation,
                                   @RequestParam(name = "customerId", required = false) String customerId) {
        if (!staff()) {
            return denied();
        }
        if (blank(customerId)) {
            return badRequest("customerId 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        ConversationMemoryService.Usage usage = memory.usage(identity.tenantId(), customerId, conversation);
        return ResponseEntity.ok(Map.of("promptTokens", usage.promptTokens(),
                "completionTokens", usage.completionTokens()));
    }

    @GetMapping("/{conversation}/checkpoints")
    public ResponseEntity<?> checkpoints(@PathVariable String conversation,
                                         @RequestParam(name = "customerId", required = false) String customerId,
                                         @RequestParam(name = "keyword", required = false) String keyword,
                                         @RequestParam(name = "page", defaultValue = "0") int page,
                                         @RequestParam(name = "size", defaultValue = "20") int size) {
        if (!staff()) {
            return denied();
        }
        if (blank(customerId)) {
            return badRequest("customerId 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        return ResponseEntity.ok(memory.checkpoints(identity.tenantId(), customerId, conversation,
                keyword, page, size));
    }

    @GetMapping("/{conversation}/checkpoints/{checkpointId}")
    public ResponseEntity<?> checkpoint(@PathVariable String conversation,
                                        @PathVariable String checkpointId,
                                        @RequestParam(name = "customerId", required = false) String customerId) {
        if (!staff()) {
            return denied();
        }
        if (blank(customerId)) {
            return badRequest("customerId 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        return memory.checkpoint(identity.tenantId(), customerId, conversation, checkpointId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(Map.of("code", "memory.checkpoint.not_found", "message", "检查点不存在")));
    }

    /**
     * 删除摘要与槽位：不删检查点、不删用量计数；写 {@code summary.delete} 审计（不含摘要正文）。
     */
    @DeleteMapping("/{conversation}")
    public ResponseEntity<?> delete(@PathVariable String conversation,
                                    @RequestParam(name = "customerId", required = false) String customerId) {
        if (!staff()) {
            return denied();
        }
        if (blank(customerId)) {
            return badRequest("customerId 不能为空");
        }
        TenantContext.Identity identity = TenantContext.current();
        ConversationMemoryService.MemoryState deleted =
                memory.deleteSummary(identity.tenantId(), customerId, conversation);
        LinkedHashMap<String, Object> body = snapshot(deleted);
        body.put("audit", "summary.delete");
        return ResponseEntity.ok(body);
    }

    private static LinkedHashMap<String, Object> snapshot(ConversationMemoryService.MemoryState state) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", state.conversationId());
        body.put("summary", state.summary());
        body.put("slots", state.slots());
        body.put("status", state.status());
        body.put("deleted", state.deleted());
        body.put("updatedAt", state.updatedAt());
        return body;
    }

    private static boolean staff() {
        if (!TenantContext.present()) {
            return false;
        }
        UserRole role = TenantContext.current().role();
        return role == UserRole.AGENT || role == UserRole.ADMIN;
    }

    private static ResponseEntity<?> denied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("code", "role.denied", "message", "该功能需要坐席或管理员账号"));
    }

    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("code", "request.invalid", "message", message));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}

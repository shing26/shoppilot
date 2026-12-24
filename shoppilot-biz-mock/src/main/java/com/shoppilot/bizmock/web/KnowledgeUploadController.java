package com.shoppilot.bizmock.web;

import com.shoppilot.bizmock.service.KnowledgeUploadService;
import com.shoppilot.bizmock.service.KnowledgeUploadService.EntryInput;
import com.shoppilot.tool.audit.ActorHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AC-KB-1：网关内部使用的批量 FAQ 上传端点。
 *
 * <p>仍由 {@code InternalAuthFilter} 校验内部令牌与 {@code X-Tenant-Id}。批次状态机与
 * 整批事务都在 {@link KnowledgeUploadService}，这里只把 JSON 形状与状态码翻译清楚。
 */
@RestController
public class KnowledgeUploadController {

    private final KnowledgeUploadService service;

    public KnowledgeUploadController(KnowledgeUploadService service) {
        this.service = service;
    }

    @PostMapping("/api/knowledge/uploads")
    public ResponseEntity<?> create(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            List<EntryInput> entries = entriesOf(body.get("entries"));
            return ResponseEntity.ok(service.create(
                    text(body.get("sourceName")),
                    text(body.get("format")),
                    entries,
                    ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        }
    }

    @GetMapping("/api/knowledge/uploads")
    public ResponseEntity<?> list() {
        try {
            return ResponseEntity.ok(service.list());
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        }
    }

    @GetMapping("/api/knowledge/uploads/{batchId}")
    public ResponseEntity<?> get(@PathVariable String batchId) {
        try {
            return ResponseEntity.ok(service.get(batchId));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/publish")
    public ResponseEntity<?> publish(
            @PathVariable String batchId,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.acceptPublish(batchId, ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/effective")
    public ResponseEntity<?> effective(
            @PathVariable String batchId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.markEffective(
                    batchId,
                    number(body.get("targetEpoch"), "targetEpoch"),
                    number(body.get("kbEpoch"), "kbEpoch"),
                    ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/failed")
    public ResponseEntity<?> failed(
            @PathVariable String batchId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.markFailed(
                    batchId,
                    number(body.get("targetEpoch"), "targetEpoch"),
                    number(body.get("kbEpoch"), "kbEpoch"),
                    text(body.get("error")),
                    ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/rollback")
    public ResponseEntity<?> rollback(
            @PathVariable String batchId,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.acceptRollback(batchId, ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/rolled-back")
    public ResponseEntity<?> rolledBack(
            @PathVariable String batchId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.markRolledBack(
                    batchId,
                    number(body.get("targetEpoch"), "targetEpoch"),
                    number(body.get("kbEpoch"), "kbEpoch"),
                    ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
    }

    @PostMapping("/api/knowledge/uploads/{batchId}/rollback-failed")
    public ResponseEntity<?> rollbackFailed(
            @PathVariable String batchId,
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "X-Actor", required = false) String actor,
            @RequestHeader(value = "X-Actor-Authenticated", required = false) String authenticated) {
        try {
            return ResponseEntity.ok(service.markRollbackFailed(
                    batchId,
                    number(body.get("targetEpoch"), "targetEpoch"),
                    number(body.get("kbEpoch"), "kbEpoch"),
                    text(body.get("error")),
                    ActorHeaders.of(actor, authenticated)));
        } catch (KnowledgeUploadService.Problem problem) {
            return problem(problem);
        } catch (IllegalArgumentException invalid) {
            return badRequest(invalid.getMessage());
        }
    }

    private static List<EntryInput> entriesOf(Object raw) {
        if (!(raw instanceof List<?> list)) {
            throw new KnowledgeUploadService.Problem(400, "upload.invalid", "entries 必须是数组");
        }
        List<EntryInput> entries = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                throw new KnowledgeUploadService.Problem(400, "upload.invalid", "entry 必须是对象");
            }
            entries.add(new EntryInput(text(map.get("title")), text(map.get("body")),
                    text(map.get("intent")), text(map.get("domain"))));
        }
        return entries;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static long number(Object value, String field) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        throw new IllegalArgumentException(field + " 必须是数字");
    }

    private static ResponseEntity<?> problem(KnowledgeUploadService.Problem problem) {
        return ResponseEntity.status(problem.status()).body(Map.of("error", problem.code()));
    }

    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", message == null ? "请求体不合法" : message));
    }
}

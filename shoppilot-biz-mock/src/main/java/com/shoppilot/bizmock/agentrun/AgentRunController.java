package com.shoppilot.bizmock.agentrun;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * 网关内部留档端点（SP-2）。租户来自 InternalAuthFilter 写入的上下文，不读请求体。
 */
@RestController
@RequestMapping("/api/agent-runs")
public class AgentRunController {

    private final AgentRunService service;

    public AgentRunController(AgentRunService service) {
        this.service = service;
    }

    @PostMapping
    public AgentRunService.AgentRunView upsert(@Valid @RequestBody CreateRequest request) {
        return service.upsert(new AgentRunService.AgentRunRequest(request.answerId(), request.customerId(),
                request.conversationId(), request.intent(), request.fallbackReason(), request.cacheLayer(),
                request.degraded(), request.promptVersion(),
                request.trace() == null ? List.of() : request.trace(),
                request.plan() == null ? List.of() : request.plan(),
                request.citations() == null ? List.of() : request.citations()));
    }

    @GetMapping("/{answerId}")
    public ResponseEntity<AgentRunService.AgentRunView> get(@PathVariable String answerId) {
        return service.findVisible(answerId, Instant.now())
                .map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    public record CreateRequest(
            @NotBlank @Size(max = 64) String answerId,
            @NotBlank @Size(max = 32) String customerId,
            @NotBlank @Size(max = 64) String conversationId,
            @Size(max = 32) String intent,
            @Size(max = 40) String fallbackReason,
            @Size(max = 16) String cacheLayer,
            boolean degraded,
            @Size(max = 32) String promptVersion,
            List<Object> trace,
            List<Object> plan,
            List<Object> citations) {
    }
}

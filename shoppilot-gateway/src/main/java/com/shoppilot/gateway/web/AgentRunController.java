package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.tool.identity.UserRole;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.regex.Pattern;

/**
 * 买家可见的 Agent Run 查询入口（SP-2）。
 *
 * <p>租户、买家与角色只从已验签的 {@link TenantContext} 取。买家只能读自己的记录；
 * 坐席 / 管理员可读本租户任意记录。跨租户、跨买家与不存在一律 404，且响应体一致。
 */
@RestController
@RequestMapping("/api/v1/support/runs")
public class AgentRunController {

    private static final Pattern ANSWER_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String READ_METRIC = "shoppilot_agent_run_read_total";

    private final HttpClient http;
    private final GatewayProperties properties;
    private final ObjectMapper mapper;
    private final ApiErrorWriter errors;
    private final MeterRegistry registry;

    public AgentRunController(HttpClient http, GatewayProperties properties, ObjectMapper mapper,
                              ApiErrorWriter errors, MeterRegistry registry) {
        this.http = http;
        this.properties = properties;
        this.mapper = mapper;
        this.errors = errors;
        this.registry = registry;
    }

    @GetMapping("/{answerId}")
    public ResponseEntity<String> get(@PathVariable String answerId) {
        if (answerId == null || !ANSWER_ID.matcher(answerId).matches()) {
            return notFound();
        }
        TenantContext.Identity identity = TenantContext.current();
        GatewayProperties.BizMock config = properties.bizmock();
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(config.baseUrl() + "/api/agent-runs/" + answerId))
                .timeout(config.readTimeout())
                .header("X-Internal-Token", config.internalToken())
                .header("X-Tenant-Id", identity.tenantId())
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                counter("not_found");
                return notFound();
            }
            if (response.statusCode() / 100 != 2) {
                counter("downstream_error");
                return errors.entity(502, ApiError.DOWNSTREAM_UNREACHABLE,
                        "业务系统返回 " + response.statusCode());
            }
            JsonNode run = mapper.readTree(response.body());
            if (!staff(identity) && !owns(identity, run.path("customerId").asText(null))) {
                counter("denied");
                return notFound();
            }
            counter("ok");
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response.body());
        } catch (HttpTimeoutException timeout) {
            counter("downstream_error");
            return errors.entity(504, ApiError.DOWNSTREAM_UNREACHABLE, "业务系统响应超时");
        } catch (Exception failure) {
            counter("downstream_error");
            return errors.entity(502, ApiError.DOWNSTREAM_UNREACHABLE, "业务系统不可用");
        }
    }

    private static boolean staff(TenantContext.Identity identity) {
        return identity.role() == UserRole.AGENT || identity.role() == UserRole.ADMIN;
    }

    private static boolean owns(TenantContext.Identity identity, String customerId) {
        return identity.customerId() != null && identity.customerId().equals(customerId);
    }

    /** 三种不可见原因共用同一形态：空体 404，不通过文案泄露记录是否存在。 */
    private static ResponseEntity<String> notFound() {
        return ResponseEntity.notFound().build();
    }

    private void counter(String result) {
        registry.counter(READ_METRIC, "result", result).increment();
    }
}

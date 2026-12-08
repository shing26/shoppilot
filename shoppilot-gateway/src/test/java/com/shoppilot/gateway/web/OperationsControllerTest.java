package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 运营 summary 的 SLA 计数口径（S-P1 / 票 246，契约 §3.1 第 4 条）。
 *
 * <p>不启 Spring：只钉「未解决 + 已打超时戳或截止已过」这一条纯函数，避免把整条 HTTP
 * 代理链的失败混进口径判断。AGENT/ADMIN/ops token 的准入由
 * {@link OpsAuthorizationInterceptorTest} 覆盖。
 */
class OperationsControllerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-09T10:00:00Z");

    @Test
    @DisplayName("未解决且已打超时戳，或 SLA 已过 → 计入；未来截止不计")
    void countsOnlyUnresolvedOverdueTickets() throws Exception {
        JsonNode tickets = JSON.readTree("""
                [
                  {"id":"A","status":"OPEN","escalatedAt":"2026-12-09T09:00:00Z","slaDeadline":"2026-12-10T10:00:00Z"},
                  {"id":"B","status":"OPEN","slaDeadline":"2026-12-09T09:00:00Z"},
                  {"id":"C","status":"OPEN","slaDeadline":"2026-12-10T10:00:00Z"},
                  {"id":"D","status":"RESOLVED","escalatedAt":"2026-12-09T09:00:00Z","slaDeadline":"2026-12-09T09:00:00Z"}
                ]
                """);

        assertEquals(2L, OpsController.countOverdueTickets(tickets, NOW));
    }

    @Test
    @DisplayName("缺少截止时间、时间戳不可解析、非数组 → 不凭空多报")
    void malformedOrMissingDataIsNotCounted() throws Exception {
        JsonNode tickets = JSON.readTree("""
                [
                  {"id":"A","status":"OPEN"},
                  {"id":"B","status":"OPEN","slaDeadline":"not-an-instant"},
                  {"id":"C","status":"OPEN","slaDeadline":null}
                ]
                """);

        assertEquals(0L, OpsController.countOverdueTickets(tickets, NOW));
        assertEquals(0L, OpsController.countOverdueTickets(JSON.readTree("{}"), NOW));
        assertEquals(0L, OpsController.countOverdueTickets(null, NOW));
    }
}

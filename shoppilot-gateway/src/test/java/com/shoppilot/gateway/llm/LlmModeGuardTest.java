package com.shoppilot.gateway.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.config.GatewayProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 默认 Mock 安全与真实模型分支的 JVM 证据（Aftercare-P0）。
 *
 * <p>不要求真实模型在线：dev 分支用 JDK 自带 HttpServer 充当本地 OpenAI 兼容端点，
 * 只证明请求确实打到配置的端点、Bearer 头正确、指标按 mode=dev 记账；不把本地假端点
 * 当成模型质量证据。
 */
class LlmModeGuardTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final AtomicReference<String> LAST_AUTHORIZATION = new AtomicReference<>();
    private static HttpServer server;
    private static String baseUrl;

    @BeforeAll
    static void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", LlmModeGuardTest::handleCompletions);
        server.createContext("/api/chat", LlmModeGuardTest::handleOllamaChat);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    @BeforeEach
    void resetStub() {
        REQUESTS.set(0);
        LAST_AUTHORIZATION.set(null);
    }

    private static void handleCompletions(HttpExchange exchange) throws IOException {
        REQUESTS.incrementAndGet();
        LAST_AUTHORIZATION.set(exchange.getRequestHeaders().getFirst("Authorization"));
        try (InputStream ignored = exchange.getRequestBody()) {
            ignored.readAllBytes();
        }
        byte[] payload = """
                {"choices":[{"message":{"content":"fake-endpoint-ok"}}],
                 "usage":{"prompt_tokens":2,"completion_tokens":3}}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private static void handleOllamaChat(HttpExchange exchange) throws IOException {
        REQUESTS.incrementAndGet();
        byte[] payload = """
                {"message":{"role":"assistant","content":"ollama-stub-ok"},
                 "prompt_eval_count":2,"eval_count":3}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private static GatewayProperties.Llm llm(String mode, String endpoint, String apiKey) {
        return new GatewayProperties.Llm(mode, endpoint, apiKey, "test-model", 0.0d,
                Duration.ofMillis(200), Duration.ofSeconds(2), 200_000L,
                baseUrl, "qwen2.5:3b",
                Duration.ofMillis(1), Duration.ofMillis(1), 1024, "", "", "");
    }

    private static GatewayProperties properties(GatewayProperties.Llm llm) {
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.llm()).thenReturn(llm);
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(false, ""));
        return properties;
    }

    private static LlmGateway gateway(String mode, String endpoint, String apiKey,
                                      MeterRegistry registry) {
        return new LlmGateway(HttpClient.newHttpClient(), MAPPER,
                properties(llm(mode, endpoint, apiKey)), mock(TokenBudget.class),
                registry, mock(LlmFaultInjector.class), new PromptCatalog());
    }

    private static LlmTypes.Request request() {
        return new LlmTypes.Request(
                List.of(LlmTypes.Message.system("你是客服"), LlmTypes.Message.user("查一下订单 90001")),
                List.of(), 0.0d);
    }

    @Test
    @DisplayName("application.yml 缺省 LLM 模式为 demo（不依赖环境变量也能安全启动）")
    void applicationYmlDefaultsToDemo() throws IOException {
        try (InputStream in = LlmModeGuardTest.class.getResourceAsStream("/application.yml")) {
            String yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertThat(yaml).contains("mode: ${SHOPPILOT_LLM_MODE:demo}");
        }
    }

    @Test
    @DisplayName("未配置外部端点时 demo 走本地模板：不构造远端客户端、不发出任何 HTTP 请求")
    void demoModeNeverCallsExternalEndpoint() {
        MeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = gateway("demo", baseUrl + "/v1", "fake-dev-key", registry);

        LlmTypes.Reply reply = gateway.complete(request());

        assertThat(gateway.mode()).isEqualTo("demo");
        assertThat(reply.content()).isNotBlank();
        assertThat(REQUESTS).hasValue(0);
        assertThat(registry.get("shoppilot_llm_calls_total")
                .tag("mode", "demo").tag("kind", "complete").counter().count()).isEqualTo(1.0d);
        assertThat(registry.getMeters())
                .allSatisfy(meter -> assertThat(meter.getId().getTag("mode")).isEqualTo("demo"));
    }

    @Test
    @DisplayName("dev 缺 key/空白 key/占位 key：在创建客户端前拒绝，且假端点收到 0 次请求")
    void devRejectsMissingAndPlaceholderKeysBeforeAnyCall() {
        for (String invalidKey : List.of("", "   ", "sk-replace-me", "replace-with-test-key")) {
            assertThatThrownBy(() -> gateway("dev", baseUrl + "/v1", invalidKey, new SimpleMeterRegistry()))
                    .as("key=%s", invalidKey)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SHOPPILOT_LLM_API_KEY")
                    .hasMessageContaining("dev");
        }
        assertThat(REQUESTS).hasValue(0);
    }

    @Test
    @DisplayName("dev 空 base-url：启动前拒绝，点名变量与模式，不发请求")
    void devRejectsBlankBaseUrlBeforeAnyCall() {
        assertThatThrownBy(() -> gateway("dev", "   ", "test-local-key", new SimpleMeterRegistry()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SHOPPILOT_LLM_BASE_URL")
                .hasMessageContaining("dev");
        assertThat(REQUESTS).hasValue(0);
    }

    @Test
    @DisplayName("未知/空模式 fail-closed，绝不落进云端 else 分支")
    void unknownModeFailsClosed() {
        for (String mode : java.util.Arrays.asList(null, "", "Development", "openai")) {
            assertThatThrownBy(() -> gateway(mode, baseUrl + "/v1", "test-local-key",
                    new SimpleMeterRegistry()))
                    .as("mode=%s", mode)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("SHOPPILOT_LLM_MODE");
        }
        assertThat(REQUESTS).hasValue(0);
    }

    @Test
    @DisplayName("dev + 本地假 OpenAI 端点：请求命中 /v1/chat/completions、Bearer 正确、指标 mode=dev 递增")
    void devModeProvesRealClientBranchWithFakeEndpoint() {
        MeterRegistry registry = new SimpleMeterRegistry();
        LlmGateway gateway = gateway("dev", baseUrl + "/v1", "fake-local-key", registry);

        LlmTypes.Reply reply = gateway.complete(request());

        assertThat(gateway.mode()).isEqualTo("dev");
        assertThat(reply.content()).isEqualTo("fake-endpoint-ok");
        assertThat(REQUESTS).hasValue(1);
        assertThat(LAST_AUTHORIZATION.get()).isEqualTo("Bearer fake-local-key");
        Counter devCalls = registry.get("shoppilot_llm_calls_total")
                .tag("mode", "dev").tag("kind", "complete").counter();
        assertThat(devCalls.count()).isEqualTo(1.0d);
        assertThat(registry.getMeters())
                .allSatisfy(meter -> assertThat(meter.getId().getTag("mode")).isEqualTo("dev"));
    }
}

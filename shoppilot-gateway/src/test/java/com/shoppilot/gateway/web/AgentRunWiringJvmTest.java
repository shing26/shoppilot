package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.AgentResult;
import com.shoppilot.gateway.agent.AgentStateMachine;
import com.shoppilot.gateway.agent.FallbackReason;
import com.shoppilot.gateway.agent.PromptCatalog;
import com.shoppilot.gateway.agentrun.AgentRunRecorder;
import com.shoppilot.gateway.cache.CacheService;
import com.shoppilot.gateway.feedback.FeedbackService;
import com.shoppilot.gateway.identity.RequestTrace;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ratelimit.RateLimitService;
import com.shoppilot.tool.Intent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 同步与 SSE 两条回答路径都要在完成后落一条 run，且 answerId 与响应中的一致（SP-2 / AC1）。
 */
class AgentRunWiringJvmTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TenantContext.Identity IDENTITY =
            new TenantContext.Identity("T001", "C001", "conv-1");
    private static final AgentResult RESULT = new AgentResult("答", Intent.POLICY_RETURN, "T1",
            CacheService.Layer.NONE, List.of("POLICY-RETURN-01"),
            List.of(new AgentResult.TraceStep("INTAKE", 1L, "tenant=T001"),
                    new AgentResult.TraceStep("REPLY", 2L, "streaming")),
            FallbackReason.TOOL_UNAVAILABLE, "T-9", false, 11, 7, false, true, "prompt-v1",
            List.of(new AgentResult.PlanStep("queryOrderDetail", "OK", 12L,
                    Map.of("orderNo", "90001"), 1, false)),
            AgentResult.ContextComposition.NONE,
            List.of(new AgentResult.CitationDetail("POLICY-RETURN-01", "七天无理由", "退货政策")));

    private SimpleMeterRegistry registry;
    private AgentRunRecorder recorder;
    private AgentStateMachine agent;
    private ChatController controller;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        RequestTrace.start();
        RequestTrace.bind(IDENTITY);
        TenantContext.set(IDENTITY);

        recorder = mock(AgentRunRecorder.class);
        agent = mock(AgentStateMachine.class);
        when(agent.run(anyString(), any(), any())).thenReturn(RESULT);
        ChatAdmission admission = mock(ChatAdmission.class);
        when(admission.check(any(), any()))
                .thenReturn(new ChatAdmission.Guard(RateLimitService.Decision.pass(), null));
        controller = new ChatController(agent, MAPPER, registry, new PromptCatalog(),
                mock(FeedbackService.class), admission, recorder);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
        RequestTrace.clear();
        registry.close();
    }

    @Test
    @DisplayName("同步 /chat：响应 answerId 与落档 answerId 一致")
    void syncChatRecordsTheSameAnswerId() throws Exception {
        MvcResult result = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/api/v1/support/chat").contentType(APPLICATION_JSON)
                        .content("{\"query\":\"七天无理由怎么退\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String answerId = MAPPER.readTree(result.getResponse().getContentAsString())
                .path("answerId").asText();

        assertThat(answerId).isNotBlank();
        verify(recorder).recordAsync(eq(answerId), same(RESULT));
    }

    @Test
    @DisplayName("SSE /chat/stream：done 帧 answerId 与落档 answerId 一致")
    void streamChatRecordsTheSameAnswerId() throws Exception {
        CountDownLatch recorded = new CountDownLatch(1);
        doAnswer(invocation -> {
            recorded.countDown();
            return null;
        }).when(recorder).recordAsync(anyString(), any());

        String traceId = RequestTrace.traceId();
        SseEmitter emitter = controller.stream(new ChatController.ChatRequest("七天无理由怎么退", null),
                new MockHttpServletRequest(), new MockHttpServletResponse());

        assertThat(recorded.await(5, TimeUnit.SECONDS)).isTrue();
        verify(recorder).recordAsync(eq(traceId), same(RESULT));
        assertThat(emitter).isNotNull();
    }
}

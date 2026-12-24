package com.shoppilot.gateway.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.KbUploadException;
import com.shoppilot.gateway.knowledge.KbUploadService;
import com.shoppilot.tool.identity.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AC-KB-1：上传端点的鉴权、原始字节入口、413 上限与错误形状。 */
class KbUploadControllerTest {

    private static final String OPS_TOKEN = "unit-ops-token";
    private static final String BASE = "/api/v1/support/ops/knowledge/uploads";

    private final ObjectMapper json = new ObjectMapper();
    private final GatewayProperties properties = mock(GatewayProperties.class);
    private final KbUploadService service = mock(KbUploadService.class);
    private final ApiErrorWriter writer = new ApiErrorWriter(json);

    @BeforeEach
    void setUp() {
        when(properties.ops()).thenReturn(new GatewayProperties.Ops(true, OPS_TOKEN));
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("买家无运维权限：所有上传端点 403 role.denied，service 零调用且不读文件")
    void buyerIsDenied() throws Exception {
        identity(UserRole.BUYER);

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(BASE)
                .param("fileName", "faq.md").content("## 条款\n正文")).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("role.denied");
        verify(service, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("AGENT 原始字节上传：query 元数据透传，返回预览 JSON")
    void agentUploadsRawBytes() throws Exception {
        identity(UserRole.AGENT);
        KbUploadService.UploadBatchView view = new KbUploadService.UploadBatchView(
                "u-test.md", "faq.md", "MD", "DRAFT", null, 1, 1,
                List.of(new KbUploadService.EntryView("KU-1", "退货", "## 退货\n正文",
                        "POLICY_RETURN", "ECOMMERCE", "SHOP", "DRAFT", null, null)),
                List.of(new KbUploadService.ChunkView("rule-1", "rev-KU-1", "退货", "退货 > 正文", "正文")));
        when(service.create(eq("faq.md"), any(byte[].class), eq("退货"), eq("POLICY_RETURN"),
                eq("ECOMMERCE"))).thenReturn(view);

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(BASE)
                .param("fileName", "faq.md").param("title", "退货")
                .param("intent", "POLICY_RETURN").param("domain", "ECOMMERCE")
                .contentType(MediaType.TEXT_MARKDOWN)
                .content("## 退货\n正文".getBytes(StandardCharsets.UTF_8))).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("\"batchId\":\"u-test.md\"", "\"chunkCount\":1",
                "\"ruleId\":\"rule-1\"");
        verify(service).create(eq("faq.md"), any(byte[].class), eq("退货"),
                eq("POLICY_RETURN"), eq("ECOMMERCE"));
    }

    @Test
    @DisplayName("解析错误使用网关统一信封；下游 409 保留 {error} 形状")
    void mapsGatewayAndDownstreamErrors() throws Exception {
        identity(UserRole.AGENT);
        when(service.create(any(), any(), any(), any(), any())).thenThrow(
                new KbUploadException(400, "kb.upload.encoding", "文件不是合法 UTF-8 编码"));

        MvcResult gatewayError = mvc().perform(MockMvcRequestBuilders.post(BASE)
                .param("fileName", "faq.md").content(new byte[]{(byte) 0xff})).andReturn();
        assertThat(gatewayError.getResponse().getStatus()).isEqualTo(400);
        assertThat(gatewayError.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("\"code\":\"kb.upload.encoding\"", "\"traceId\"");

        identity(UserRole.AGENT);
        when(service.publish("u-1")).thenThrow(
                new KbUploadException(409, "upload.effective", "已经生效", true));
        MvcResult downstreamError = mvc().perform(
                MockMvcRequestBuilders.post(BASE + "/u-1/publish")).andReturn();
        assertThat(downstreamError.getResponse().getStatus()).isEqualTo(409);
        assertThat(downstreamError.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo("{\"error\":\"upload.effective\"}");
    }

    @Test
    @DisplayName("超过 1 MiB 的请求体在控制器读取阶段 413，不进入解析与下游")
    void rejectsOversizedBodyBeforeService() throws Exception {
        identity(UserRole.AGENT);
        byte[] oversized = new byte[1_048_577];

        MvcResult result = mvc().perform(MockMvcRequestBuilders.post(BASE)
                .param("fileName", "faq.md").content(oversized)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(413);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("\"code\":\"kb.upload.too_large\"");
        verify(service, never()).create(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("有效 X-Ops-Token 放行买家令牌；trace 字面路径不被 {batchId} 吞掉")
    void opsTokenAndLiteralTraceRouteWork() throws Exception {
        identity(UserRole.BUYER);
        when(service.trace("rule-1")).thenReturn(new KbUploadService.TraceView(
                "rule-1", "u-1", "faq.md", "KU-1", "rev-KU-1", "退货", "POLICY_RETURN",
                "ECOMMERCE", "SHOP", "退货 > 正文", 5L, 5L));

        MvcResult result = mvc().perform(MockMvcRequestBuilders.get(BASE + "/trace")
                .param("ruleId", "rule-1").header("X-Ops-Token", OPS_TOKEN)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("\"batchId\":\"u-1\"", "\"entryId\":\"KU-1\"");
        verify(service).trace("rule-1");
    }

    private void identity(UserRole role) {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-kb", role, "U-1"));
    }

    private MockMvc mvc() {
        KbUploadController controller = new KbUploadController(service, properties, writer, json);
        return MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new OpsAuthorizationInterceptor(properties, writer))
                .build();
    }
}

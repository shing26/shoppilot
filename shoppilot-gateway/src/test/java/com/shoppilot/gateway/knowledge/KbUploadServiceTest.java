package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ingest.MarkdownChunker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** AC-KB-1：网关上传编排、预览 ruleId、发布/回滚映射与引用回溯。 */
class KbUploadServiceTest {

    private KbUploadClient client;
    private KnowledgePublishService publishService;
    private KbEpoch kbEpoch;
    private KbUploadService service;

    @BeforeEach
    void setUp() {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-kb"));
        client = mock(KbUploadClient.class);
        publishService = mock(KnowledgePublishService.class);
        kbEpoch = mock(KbEpoch.class);
        when(kbEpoch.current()).thenReturn(7L);
        service = new KbUploadService(client, publishService, kbEpoch);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("非法上传在网关解析阶段失败，biz-mock 客户端零调用")
    void invalidUploadNeverCallsBizMock() {
        assertThatThrownBy(() -> service.create("bad.txt", new byte[]{1}, null, null, null))
                .isInstanceOfSatisfying(KbUploadException.class,
                        failure -> assertThat(failure.code()).isEqualTo("kb.upload.format"));

        verifyNoInteractions(client);
    }

    @Test
    @DisplayName("预览切块使用真实 revision id，ruleId 与发布后引用口径一致")
    void previewUsesActualRevisionIdAndMatchesPublishedChunking() {
        String body = "## 退货\n买家签收后七天内可申请无理由退货。";
        String markdown = "---\ntitle: 退货政策\nintent: POLICY_RETURN\ndomain: ECOMMERCE\n---\n" + body;
        KbUploadClient.Entry entry = new KbUploadClient.Entry("KU-1", "退货政策", body,
                "POLICY_RETURN", "ECOMMERCE", "SHOP", "DRAFT", null, null);
        KbUploadClient.Batch batch = new KbUploadClient.Batch("u-test.md", "faq.md", "MD", "DRAFT",
                null, null, null, 1, "2026-12-24T00:00:00Z", List.of(entry));
        when(client.create(eq("faq.md"), eq("MD"), anyList())).thenReturn(batch);

        KbUploadService.UploadBatchView view = service.create("faq.md",
                markdown.getBytes(StandardCharsets.UTF_8), null, null, null);

        List<RuleChunk> expected = MarkdownChunker.chunk("rev-KU-1", body,
                Map.of("title", "退货政策", "intent", "POLICY_RETURN", "domain", "ECOMMERCE",
                        "scope", "SHOP", "tenant_id", "T001"), 0L);
        assertThat(view.state()).isEqualTo("DRAFT");
        assertThat(view.chunkCount()).isEqualTo(1);
        assertThat(view.chunks()).extracting(KbUploadService.ChunkView::ruleId)
                .containsExactly(expected.get(0).ruleId());
        assertThat(view.chunks()).extracting(KbUploadService.ChunkView::doc).containsExactly("rev-KU-1");
        assertThat(view.entries()).extracting(KbUploadService.EntryView::scope).containsExactly("SHOP");
    }

    @Test
    @DisplayName("trace：当前租户 EFFECTIVE 批次的 ruleId 可回溯到条目/来源/目标纪元与当前纪元")
    void tracesEffectiveBatchCitation() {
        String body = "## 运费\n退货运费按平台规则承担。";
        String ruleId = MarkdownChunker.chunk("rev-KU-9", body,
                Map.of("title", "退货运费", "intent", "POLICY_RETURN", "domain", "ECOMMERCE",
                        "scope", "SHOP", "tenant_id", "T001"), 0L).get(0).ruleId();
        KbUploadClient.Entry entry = new KbUploadClient.Entry("KU-9", "退货运费", body,
                "POLICY_RETURN", "ECOMMERCE", "SHOP", "PUBLISHED", "EFFECTIVE", 6L);
        KbUploadClient.Batch batch = new KbUploadClient.Batch("u-batch.md", "return.md", "MD",
                "EFFECTIVE", "EFFECTIVE", 6L, null, 1, "2026-12-24T00:00:00Z", List.of(entry));
        when(client.list()).thenReturn(List.of(
                new KbUploadClient.Summary("u-batch.md", "return.md", "MD", "EFFECTIVE",
                        "EFFECTIVE", 6L, null, 1, "2026-12-24T00:00:00Z"),
                new KbUploadClient.Summary("u-old.md", "old.md", "MD", "ROLLED_BACK",
                        "ROLLED_BACK", 5L, null, 1, "2026-12-23T00:00:00Z")));
        when(client.get("u-batch.md")).thenReturn(batch);

        KbUploadService.TraceView trace = service.trace(ruleId);

        assertThat(trace.batchId()).isEqualTo("u-batch.md");
        assertThat(trace.entryId()).isEqualTo("KU-9");
        assertThat(trace.doc()).isEqualTo("rev-KU-9");
        assertThat(trace.sourceName()).isEqualTo("return.md");
        assertThat(trace.headingPath()).isEqualTo("退货运费 > 运费");
        assertThat(trace.publishTargetEpoch()).isEqualTo(6L);
        assertThat(trace.currentKbEpoch()).isEqualTo(7L);
        verify(client, never()).get("u-old.md");
    }

    @Test
    @DisplayName("trace：跨租户/已回滚/伪造 ruleId 一视同仁 404，不确认批次存在")
    void traceNotFoundDoesNotLeakBatch() {
        when(client.list()).thenReturn(List.of());

        assertThatThrownBy(() -> service.trace("forged-rule"))
                .isInstanceOfSatisfying(KbUploadException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(404);
                    assertThat(failure.code()).isEqualTo("kb.upload.trace_not_found");
                });
    }

    @Test
    @DisplayName("发布/回滚成功映射为纪元推进结果，编排失败统一 502 downstream_unreachable")
    void mapsPublishAndRollbackOutcomes() {
        when(client.acceptPublish("u-batch.md")).thenReturn(null);
        when(publishService.publishUpload("u-batch.md")).thenReturn(
                new KnowledgePublishService.Outcome(true, "u-batch.md", 8L, 8L, List.of(), null));
        KbUploadService.PublishOutcome published = service.publish("u-batch.md");
        assertThat(published.state()).isEqualTo("EFFECTIVE");
        assertThat(published.targetEpoch()).isEqualTo(8L);

        when(client.acceptRollback("u-batch.md")).thenReturn(null);
        when(publishService.rollbackUpload("u-batch.md")).thenReturn(
                new KnowledgePublishService.Outcome(true, "u-batch.md", 9L, 9L, List.of(), null));
        KbUploadService.RollbackOutcome rolledBack = service.rollback("u-batch.md");
        assertThat(rolledBack.state()).isEqualTo("ROLLED_BACK");
        assertThat(rolledBack.kbEpoch()).isEqualTo(9L);

        when(client.acceptPublish("u-bad.md")).thenReturn(null);
        when(publishService.publishUpload("u-bad.md")).thenThrow(new IllegalStateException("ES 失败"));
        assertThatThrownBy(() -> service.publish("u-bad.md"))
                .isInstanceOfSatisfying(KbUploadException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(502);
                    assertThat(failure.code()).isEqualTo("downstream_unreachable");
                });
    }

    @Test
    @DisplayName("biz-mock 的 404/409 原样作为下游业务拒绝透传，不误报 502")
    void passesThroughDownstreamBusinessRejection() {
        when(client.acceptPublish("u-cross.md")).thenThrow(
                new KbUploadException(404, "upload.not_found", "不存在", true));

        assertThatThrownBy(() -> service.publish("u-cross.md"))
                .isInstanceOfSatisfying(KbUploadException.class, failure -> {
                    assertThat(failure.status()).isEqualTo(404);
                    assertThat(failure.code()).isEqualTo("upload.not_found");
                    assertThat(failure.downstream()).isTrue();
                });
        verify(publishService, never()).publishUpload(any());
    }
}

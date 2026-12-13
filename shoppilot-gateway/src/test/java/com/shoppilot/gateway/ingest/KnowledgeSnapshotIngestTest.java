package com.shoppilot.gateway.ingest;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.knowledge.EmbeddingClient;
import com.shoppilot.gateway.knowledge.EsRestClient;
import com.shoppilot.gateway.knowledge.QdrantRestClient;
import com.shoppilot.gateway.knowledge.RuleChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092 v1.1 / AC1·AC2·AC6：共享快照构建器的机器证据。
 *
 * <p>断言 target 纪元的快照包含**全部**文件语料 + 全部 PUBLISHED 修订（不是只写本次修订），
 * 两路 ruleId/kb_epoch 对齐；单路失败时按 target 纪元回滚两路。0 外部服务、0 token。
 */
class KnowledgeSnapshotIngestTest {

    private static final long TARGET = 12L;
    private static final String ES_INDEX = "policy_rules";
    private static final String COLLECTION = "rules";

    @Test
    @DisplayName("AC1/AC6：快照 = 全部文件语料 + 全部 PUBLISHED 修订，两路 ruleId/epoch 对齐")
    void buildsCompleteSnapshotAtTarget(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        Files.writeString(corpus.resolve("b.md"), "## 运费\n七天无理由退货由买家承担运费。\n");
        List<KnowledgeRevisionSource.Revision> revisions = List.of(
                new KnowledgeRevisionSource.Revision("KR-1", "T001", "fb-1", "破损理赔",
                        "## 破损理赔\n签收后 48 小时内拍照可申请全额理赔。", "POLICY_FRESH", "ECOMMERCE", "SHOP"),
                new KnowledgeRevisionSource.Revision("KR-2", "T002", "fb-2", "安装预约",
                        "## 安装预约\n本店安装服务按 72 小时预约。", "POLICY_SHIPPING", "ECOMMERCE", "SHOP"));

        Fixture f = fixture(corpus, revisions);
        KnowledgeSnapshotIngest.Snapshot built = f.ingest.build(TARGET);

        int expectedDocs = 2;
        int expectedChunks = 0;
        Set<String> expectedRuleIds = new HashSet<>();
        for (Path doc : Files.list(corpus).filter(p -> p.toString().endsWith(".md")).toList()) {
            for (RuleChunk chunk : MarkdownChunker.chunk(doc, TARGET)) {
                expectedChunks++;
                expectedRuleIds.add(chunk.ruleId());
            }
        }
        for (KnowledgeRevisionSource.Revision r : revisions) {
            for (RuleChunk chunk : MarkdownChunker.chunk("rev-" + r.id(), r.body(),
                    Map.of("title", r.title(), "intent", r.intent(), "domain", r.domain(),
                            "scope", r.scope(), "tenant_id", r.tenantId()), TARGET)) {
                expectedChunks++;
                expectedRuleIds.add(chunk.ruleId());
            }
        }
        assertThat(built.docs()).isEqualTo(expectedDocs);
        assertThat(built.revisions()).isEqualTo(revisions.size());
        assertThat(built.chunks()).isEqualTo(expectedChunks);
        assertThat(new HashSet<>(built.ruleIds())).isEqualTo(expectedRuleIds);
        assertThat(f.esIds).isEqualTo(new HashSet<>(built.ruleIds()));
        assertThat(f.qdrantIds).isEqualTo(f.esIds);
        assertThat(f.esEpochs).containsOnly(TARGET);
        assertThat(f.qdrantEpochs).containsOnly(TARGET);
        assertThat(String.join("\n", f.esTexts)).contains("48 小时内拍照", "72 小时预约", "七天无理由退货");
    }

    @Test
    @DisplayName("AC2：ES 单路失败后按 target 纪元回滚 Qdrant，纪元不推进")
    void esFailureRollsBackBothStores(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        Fixture f = fixture(corpus, List.of());
        doThrow(new IllegalStateException("ES 单路失败（测试 seam）"))
                .when(f.es).index(anyString(), anyString(), any());

        assertThatThrownBy(() -> f.ingest.build(TARGET)).isInstanceOf(IllegalStateException.class);

        ArgumentCaptor<Map<String, Object>> filter = ArgumentCaptor.forClass(Map.class);
        verify(f.qdrant).deleteByFilter(anyString(), filter.capture());
        assertThat(filter.getValue().toString()).contains("kb_epoch", "12");
        verify(f.es).deleteByRuleIds(anyString(), any(), org.mockito.ArgumentMatchers.eq(TARGET));
    }

    @Test
    @DisplayName("AC2：Qdrant 单路失败后仍按 target 纪元回滚 ES，纪元不推进")
    void qdrantFailureRollsBackEs(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        Fixture f = fixture(corpus, List.of());
        doThrow(new IllegalStateException("Qdrant 单路失败（测试 seam）"))
                .when(f.qdrant).upsert(anyString(), any());

        assertThatThrownBy(() -> f.ingest.build(TARGET)).isInstanceOf(IllegalStateException.class);
        verify(f.es).deleteByRuleIds(anyString(), any(), org.mockito.ArgumentMatchers.eq(TARGET));
    }

    @Test
    @DisplayName("AC2：回滚任一路失败即抛出，调用方可标 rollback_pending")
    void rollbackFailurePropagates(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        Fixture f = fixture(corpus, List.of());
        doThrow(new IllegalStateException("Qdrant 回滚失败（测试 seam）"))
                .when(f.qdrant).deleteByFilter(anyString(), any());

        assertThatThrownBy(() -> f.ingest.rollback(TARGET, List.of("rule-a")))
                .isInstanceOf(IllegalStateException.class);
        verify(f.es, never()).deleteByRuleIds(anyString(), any(), anyLong());
    }

    private static Fixture fixture(Path corpus, List<KnowledgeRevisionSource.Revision> revisions) {
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        when(embedding.embedWarmup(anyString())).thenReturn(new float[8]);
        QdrantRestClient qdrant = mock(QdrantRestClient.class);
        when(qdrant.ping()).thenReturn(true);
        EsRestClient es = mock(EsRestClient.class);
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.ingest()).thenReturn(new GatewayProperties.Ingest(corpus.toString()));
        when(properties.retrieval()).thenReturn(new GatewayProperties.Retrieval(
                "http://127.0.0.1:6333", "http://127.0.0.1:9200", COLLECTION, "answer_cache",
                ES_INDEX, 10, 10, 5, 60));
        when(properties.embedding()).thenReturn(new GatewayProperties.Embedding(
                "http://127.0.0.1:11434/api/embeddings", "nomic-embed-text", 8,
                Duration.ofSeconds(5), Duration.ofSeconds(60), false, null));
        KnowledgeRevisionSource source = mock(KnowledgeRevisionSource.class);
        when(source.fetchPublished()).thenReturn(revisions);
        return new Fixture(new KnowledgeSnapshotIngest(embedding, qdrant, es, properties, source),
                qdrant, es, embedding, source);
    }

    private static final class Fixture {
        final KnowledgeSnapshotIngest ingest;
        final QdrantRestClient qdrant;
        final EsRestClient es;
        final Set<String> qdrantIds = new HashSet<>();
        final Set<String> esIds = new HashSet<>();
        final Set<Long> qdrantEpochs = new HashSet<>();
        final Set<Long> esEpochs = new HashSet<>();
        final List<String> esTexts = new ArrayList<>();
        @SuppressWarnings("unused") final EmbeddingClient embedding;
        @SuppressWarnings("unused") final KnowledgeRevisionSource source;

        Fixture(KnowledgeSnapshotIngest ingest, QdrantRestClient qdrant, EsRestClient es,
                EmbeddingClient embedding, KnowledgeRevisionSource source) {
            this.ingest = ingest;
            this.qdrant = qdrant;
            this.es = es;
            this.embedding = embedding;
            this.source = source;
            doAnswer(call -> {
                List<QdrantRestClient.Point> points = call.getArgument(1);
                for (QdrantRestClient.Point point : points) {
                    qdrantIds.add(String.valueOf(point.payload().get("rule_id")));
                    qdrantEpochs.add(((Number) point.payload().get("kb_epoch")).longValue());
                }
                return null;
            }).when(qdrant).upsert(anyString(), any());
            doAnswer(call -> {
                String ruleId = call.getArgument(1);
                Map<String, Object> document = call.getArgument(2);
                esIds.add(ruleId);
                esEpochs.add(((Number) document.get("kbEpoch")).longValue());
                esTexts.add(String.valueOf(document.get("text")));
                return null;
            }).when(es).index(anyString(), anyString(), any());
        }
    }
}

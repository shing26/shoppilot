package com.shoppilot.gateway.ingest;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.knowledge.EmbeddingClient;
import com.shoppilot.gateway.knowledge.EsRestClient;
import com.shoppilot.gateway.knowledge.QdrantRestClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** AC-KB-1：整批在途修订并入同一快照，回滚批次按 ROLLING_BACK 明确跳过。 */
class KnowledgeSnapshotIngestBatchTest {

    private static final long TARGET = 21L;

    @Test
    @DisplayName("多 PENDING 修订按 id 去重并入，并从 skipped 报告移除")
    void mergesMultiplePendingRevisionsAndDeduplicates(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("base.md"), "## 基础条款\n买家签收后七天内可申请退货。\n");
        KnowledgeRevisionSource.Revision effective = revision("KR-EFF", "已生效", "EFFECTIVE");
        KnowledgeRevisionSource.Revision pendingOne = revision("KU-1", "批次一", "PENDING");
        KnowledgeRevisionSource.Revision pendingTwo = revision("KU-2", "批次二", "PENDING");
        KnowledgeRevisionSource.Revision rollingBack = revision("KU-3", "待回滚", "ROLLING_BACK");
        KnowledgeRevisionSource source = mock(KnowledgeRevisionSource.class);
        when(source.fetchPublished()).thenReturn(new KnowledgeRevisionSource.FetchResult(
                List.of(effective),
                List.of(
                        new KnowledgeRevisionSource.SkippedRevision("KU-1", "T001", "PENDING"),
                        new KnowledgeRevisionSource.SkippedRevision("KU-2", "T001", "PENDING"),
                        new KnowledgeRevisionSource.SkippedRevision("KU-3", "T001", "ROLLING_BACK"))));

        KnowledgeSnapshotIngest.Snapshot built = fixture(corpus, source)
                .build(TARGET, List.of(pendingOne, pendingTwo, pendingTwo));

        assertThat(built.revisions()).isEqualTo(3);
        assertThat(built.chunks()).isEqualTo(4);
        assertThat(built.ruleIds()).doesNotHaveDuplicates().hasSize(4);
        assertThat(built.skippedRevisions()).extracting(KnowledgeRevisionSource.SkippedRevision::id)
                .containsExactly("KU-3");
        assertThat(built.skippedRevisions()).extracting(KnowledgeRevisionSource.SkippedRevision::publishState)
                .containsExactly("ROLLING_BACK");
    }

    @Test
    @DisplayName("回滚：空在途清单只重建其余 EFFECTIVE，ROLLING_BACK 不进入新快照")
    void excludesRollingBackBatchOnRollbackRebuild(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("base.md"), "## 基础条款\n买家签收后七天内可申请退货。\n");
        KnowledgeRevisionSource.Revision effective = revision("KR-EFF", "已生效", "EFFECTIVE");
        KnowledgeRevisionSource.Revision rollingBack = revision("KU-3", "待回滚", "ROLLING_BACK");
        KnowledgeRevisionSource source = mock(KnowledgeRevisionSource.class);
        when(source.fetchPublished()).thenReturn(new KnowledgeRevisionSource.FetchResult(
                List.of(effective),
                List.of(new KnowledgeRevisionSource.SkippedRevision("KU-3", "T001", "ROLLING_BACK"))));

        KnowledgeSnapshotIngest.Snapshot built = fixture(corpus, source).build(TARGET, List.of());

        assertThat(built.revisions()).isEqualTo(1);
        assertThat(built.chunks()).isEqualTo(2);
        assertThat(built.skippedRevisions()).extracting(KnowledgeRevisionSource.SkippedRevision::id)
                .containsExactly("KU-3");
        assertThat(built.skippedRevisions()).noneMatch(skipped -> skipped.id().equals(rollingBack.id())
                && !"ROLLING_BACK".equals(skipped.publishState()));
    }

    private static KnowledgeRevisionSource.Revision revision(String id, String title, String state) {
        return new KnowledgeRevisionSource.Revision(id, "T001", "kbup:" + id, title,
                "## " + title + "\n" + title + "的正文内容。", "POLICY_RETURN", "ECOMMERCE", "SHOP", state);
    }

    private static KnowledgeSnapshotIngest fixture(Path corpus, KnowledgeRevisionSource source) {
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        when(embedding.embedWarmup(anyString())).thenReturn(new float[8]);
        QdrantRestClient qdrant = mock(QdrantRestClient.class);
        when(qdrant.ping()).thenReturn(true);
        EsRestClient es = mock(EsRestClient.class);
        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.ingest()).thenReturn(new GatewayProperties.Ingest(corpus.toString()));
        when(properties.retrieval()).thenReturn(new GatewayProperties.Retrieval(
                "http://127.0.0.1:6333", "http://127.0.0.1:9200", "rules", "answer_cache",
                "policy_rules", 10, 10, 5, 60));
        when(properties.embedding()).thenReturn(new GatewayProperties.Embedding(
                "http://127.0.0.1:11434/api/embeddings", "nomic-embed-text", 8,
                Duration.ofSeconds(5), Duration.ofSeconds(60), false, null));
        return new KnowledgeSnapshotIngest(embedding, qdrant, es, properties, source);
    }
}

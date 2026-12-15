package com.shoppilot.gateway.ingest;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.EmbeddingClient;
import com.shoppilot.gateway.knowledge.EsRestClient;
import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import com.shoppilot.gateway.knowledge.PublishStateClient;
import com.shoppilot.gateway.knowledge.QdrantRestClient;
import com.shoppilot.gateway.knowledge.RuleChunk;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
                        "## 破损理赔\n签收后 48 小时内拍照可申请全额理赔。", "POLICY_FRESH", "ECOMMERCE", "SHOP",
                        "EFFECTIVE"),
                new KnowledgeRevisionSource.Revision("KR-2", "T002", "fb-2", "安装预约",
                        "## 安装预约\n本店安装服务按 72 小时预约。", "POLICY_SHIPPING", "ECOMMERCE", "SHOP",
                        null));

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
        assertThat(built.skippedRevisions()).isEmpty();
        assertThat(String.join("\n", f.esTexts)).contains("48 小时内拍照", "72 小时预约", "七天无理由退货");
    }

    @Test
    @DisplayName("B19-SP / AC2：真实拉取源 + 快照：FAILED / PENDING 跳过并报告，正文不进两路；历史 NULL 仍收录")
    void failedAndPendingRevisionsAreExcludedFromSnapshot(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        String rows = """
                [
                  {"id":"KR-EFF","tenantId":"T001","feedbackId":"fb-1","title":"已生效条款",
                   "body":"## 已生效条款\\n生效条款原句甲乙丙，必须进入快照。","intent":"POLICY_RETURN",
                   "domain":"ECOMMERCE","scope":"SHOP","publishState":"EFFECTIVE"},
                  {"id":"KR-OLD","tenantId":"T001","feedbackId":"fb-2","title":"历史条款",
                   "body":"## 历史条款\\n历史无子状态条款原句丁戊己，兼容收录。","intent":"POLICY_SHIPPING",
                   "domain":"GENERAL","scope":"PLATFORM"},
                  {"id":"KR-FAILED","tenantId":"T001","feedbackId":"fb-3","title":"失败条款",
                   "body":"## 失败条款\\n失败发布条款原句庚辛壬，严禁进入快照。","intent":"POLICY_RETURN",
                   "domain":"ECOMMERCE","scope":"SHOP","publishState":"FAILED"},
                  {"id":"KR-WAIT","tenantId":"T002","feedbackId":"fb-4","title":"在途条款",
                   "body":"## 在途条款\\n孤儿在途条款原句癸子丑，全量 ingest 不得收录。","intent":"POLICY_FRESH",
                   "domain":"ECOMMERCE","scope":"SHOP","publishState":"PENDING"}
                ]
                """;
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/admin/knowledge/revisions", exchange -> {
            byte[] bytes = rows.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.setExecutor(Executors.newSingleThreadExecutor());
        server.start();
        try {
            GatewayProperties sourceProps = mock(GatewayProperties.class);
            when(sourceProps.bizmock()).thenReturn(new GatewayProperties.BizMock(
                    "http://127.0.0.1:" + server.getAddress().getPort(), "internal",
                    Duration.ofSeconds(2), Duration.ofSeconds(2)));
            KnowledgeRevisionSource realSource = new KnowledgeRevisionSource(
                    HttpClient.newHttpClient(), sourceProps, new ObjectMapper());
            Fixture f = fixtureWithSource(corpus, realSource);

            KnowledgeSnapshotIngest.Snapshot built = f.ingest.build(TARGET, null);

            assertThat(built.revisions()).isEqualTo(2);
            assertThat(built.skippedRevisions()).extracting(KnowledgeRevisionSource.SkippedRevision::id)
                    .containsExactly("KR-FAILED", "KR-WAIT");
            assertThat(built.skippedRevisions()).extracting(KnowledgeRevisionSource.SkippedRevision::publishState)
                    .containsExactly("FAILED", "PENDING");
            String esText = String.join("\n", f.esTexts);
            assertThat(esText).contains("生效条款原句甲乙丙", "历史无子状态条款原句丁戊己", "买家签收后七天内可无理由退货")
                    .doesNotContain("失败发布条款原句庚辛壬", "孤儿在途条款原句癸子丑");
            assertThat(f.esIds).isEqualTo(f.qdrantIds);
            assertThat(f.esIds).noneMatch(id -> id.contains("KR-FAILED") || id.contains("KR-WAIT"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("B19-SP / AC3：在途修订（PENDING）显式纳入快照且只收录一次，并从 skipped 报告移除")
    void inFlightRevisionIsIncludedOnceAndRemovedFromSkipped(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        List<KnowledgeRevisionSource.Revision> included = List.of(new KnowledgeRevisionSource.Revision(
                "KR-EFF", "T001", "fb-1", "已生效条款", "## 已生效条款\n已生效条款原句甲乙丙。",
                "POLICY_RETURN", "ECOMMERCE", "SHOP", "EFFECTIVE"));
        List<KnowledgeRevisionSource.SkippedRevision> skipped = List.of(
                new KnowledgeRevisionSource.SkippedRevision("KR-INF", "T001", "PENDING"));
        Fixture f = fixture(corpus, included, skipped);
        KnowledgeRevisionSource.Revision inFlight = new KnowledgeRevisionSource.Revision(
                "KR-INF", "T001", "fb-2", "在途条款", "## 在途条款\n在途修订原句丁戊己，必须进入本次快照。",
                "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING");

        KnowledgeSnapshotIngest.Snapshot built = f.ingest.build(TARGET, inFlight);

        assertThat(built.revisions()).isEqualTo(2);
        assertThat(built.skippedRevisions()).isEmpty();
        assertThat(String.join("\n", f.esTexts)).contains("在途修订原句丁戊己", "已生效条款原句甲乙丙");
        List<RuleChunk> expectedInFlight = MarkdownChunker.chunk("rev-KR-INF", inFlight.body(),
                Map.of("title", inFlight.title(), "intent", inFlight.intent(), "domain", inFlight.domain(),
                        "scope", inFlight.scope(), "tenant_id", inFlight.tenantId()), TARGET);
        for (RuleChunk chunk : expectedInFlight) {
            assertThat(built.ruleIds()).contains(chunk.ruleId());
            assertThat(f.esIds).contains(chunk.ruleId());
            assertThat(f.qdrantIds).contains(chunk.ruleId());
        }
        assertThat(built.ruleIds()).doesNotHaveDuplicates();
    }

    @Test
    @DisplayName("B19-SP / AC3：在途修订已在拉取结果中时按 id 去重，不重复切块/计入")
    void inFlightRevisionAlreadyIncludedIsDeduplicated(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        KnowledgeRevisionSource.Revision inFlight = new KnowledgeRevisionSource.Revision(
                "KR-INF", "T001", "fb-2", "在途条款", "## 在途条款\n在途修订原句丁戊己。",
                "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING");
        Fixture f = fixture(corpus, List.of(inFlight), List.of());

        KnowledgeSnapshotIngest.Snapshot built = f.ingest.build(TARGET, inFlight);

        assertThat(built.revisions()).isEqualTo(1);
        assertThat(built.skippedRevisions()).isEmpty();
        assertThat(built.ruleIds()).doesNotHaveDuplicates();
        long inFlightMentions = f.esTexts.stream().filter(text -> text.contains("在途修订原句丁戊己")).count();
        assertThat(inFlightMentions).isEqualTo(1);
    }

    @Test
    @DisplayName("B19-SP / AC2·D4：全量 IngestRunner 完成日志显式打印跳过未生效修订计数与明细")
    void ingestRunnerLogsSkippedRevisions(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        List<KnowledgeRevisionSource.Revision> included = List.of(new KnowledgeRevisionSource.Revision(
                "KR-EFF", "T001", "fb-1", "已生效", "## 已生效\n生效条款。", "POLICY_RETURN",
                "ECOMMERCE", "SHOP", "EFFECTIVE"));
        List<KnowledgeRevisionSource.SkippedRevision> skipped = List.of(
                new KnowledgeRevisionSource.SkippedRevision("KR-FAILED", "T001", "FAILED"),
                new KnowledgeRevisionSource.SkippedRevision("KR-WAIT", "T002", "PENDING"));
        Fixture f = fixture(corpus, included, skipped);

        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        KbEpoch kbEpoch = mock(KbEpoch.class);
        when(kbEpoch.current()).thenReturn(4L);
        when(kbEpoch.bumpTo(anyLong())).thenAnswer(invocation -> invocation.getArgument(0));
        IngestRunner runner = new IngestRunner(kbEpoch, f.ingest,
                mock(org.springframework.context.ConfigurableApplicationContext.class), redisson);

        Logger logger = (Logger) LoggerFactory.getLogger(IngestRunner.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            runner.ingest();
        } finally {
            logger.detachAppender(appender);
        }

        String logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(logs).contains("跳过未生效修订=2", "KR-FAILED", "FAILED", "KR-WAIT", "PENDING");
        assertThat(String.join("\n", f.esTexts)).doesNotContain("失败发布");
    }

    @Test
    @DisplayName("B19-SP / AC3：发布路径传入在途修订，历史 FAILED 不进入 target 快照，成功后才 markEffective")
    @SuppressWarnings("unchecked")
    void publishPathIncludesInFlightAndExcludesFailed(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("a.md"), "## 七天退货\n买家签收后七天内可无理由退货。\n");
        List<KnowledgeRevisionSource.Revision> included = List.of(new KnowledgeRevisionSource.Revision(
                "KR-EFF", "T001", "fb-1", "已生效条款", "## 已生效条款\n已生效条款原句甲乙丙。",
                "POLICY_RETURN", "ECOMMERCE", "SHOP", "EFFECTIVE"));
        List<KnowledgeRevisionSource.SkippedRevision> skipped = List.of(
                new KnowledgeRevisionSource.SkippedRevision("KR-INF", "T001", "PENDING"),
                new KnowledgeRevisionSource.SkippedRevision("KR-FAILED", "T001", "FAILED"));
        Fixture f = fixture(corpus, included, skipped);
        String inFlightBody = "## 在途条款\n在途修订原句丁戊己，必须进入本次快照。";

        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn("11");
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(12L);
        KbEpoch kbEpoch = new KbEpoch(redis);
        PublishStateClient state = mock(PublishStateClient.class);
        when(state.fetch("KR-INF")).thenReturn(new PublishStateClient.Revision(
                "KR-INF", "T001", "在途条款", inFlightBody, "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING", null));

        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-publish"));
        try {
            KnowledgePublishService service = new KnowledgePublishService(redisson, kbEpoch, state, f.ingest);
            KnowledgePublishService.Outcome outcome = service.publish("KR-INF");

            assertThat(outcome.effective()).isTrue();
            assertThat(outcome.targetEpoch()).isEqualTo(12L);
            List<RuleChunk> expectedInFlight = MarkdownChunker.chunk("rev-KR-INF", inFlightBody,
                    Map.of("title", "在途条款", "intent", "POLICY_FRESH", "domain", "ECOMMERCE",
                            "scope", "SHOP", "tenant_id", "T001"), 12L);
            for (RuleChunk chunk : expectedInFlight) {
                assertThat(outcome.ruleIds()).contains(chunk.ruleId());
                assertThat(f.esIds).contains(chunk.ruleId());
                assertThat(f.qdrantIds).contains(chunk.ruleId());
            }
            assertThat(outcome.ruleIds()).doesNotHaveDuplicates()
                    .noneMatch(id -> id.contains("KR-FAILED"));
            assertThat(f.esIds).isEqualTo(f.qdrantIds)
                    .noneMatch(id -> id.contains("KR-FAILED"));
            assertThat(String.join("\n", f.esTexts))
                    .contains("在途修订原句丁戊己", "买家签收后七天内可无理由退货")
                    .doesNotContain("失败发布");
            verify(state).markEffective(eq("KR-INF"), eq(12L), eq(12L));
            verify(state, never()).markFailed(anyString(), anyLong(), anyLong(), anyString());
        } finally {
            TenantContext.clear();
        }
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
        return fixture(corpus, revisions, List.of());
    }

    private static Fixture fixture(Path corpus, List<KnowledgeRevisionSource.Revision> revisions,
                                   List<KnowledgeRevisionSource.SkippedRevision> skipped) {
        KnowledgeRevisionSource source = mock(KnowledgeRevisionSource.class);
        when(source.fetchPublished()).thenReturn(new KnowledgeRevisionSource.FetchResult(revisions, skipped));
        return fixtureWithSource(corpus, source);
    }

    private static Fixture fixtureWithSource(Path corpus, KnowledgeRevisionSource source) {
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

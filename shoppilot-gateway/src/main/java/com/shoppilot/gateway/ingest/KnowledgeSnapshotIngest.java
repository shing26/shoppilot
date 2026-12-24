package com.shoppilot.gateway.ingest;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.knowledge.EmbeddingClient;
import com.shoppilot.gateway.knowledge.EsRestClient;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import com.shoppilot.gateway.knowledge.QdrantRestClient;
import com.shoppilot.gateway.knowledge.RuleChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * B14-SP / ADR 0092 v1.1：发布与全量 ingest 共用的「新纪元完整快照」构建器。
 *
 * <p>快照 = 文件语料 + 全部 {@code PUBLISHED} 修订（含刚由发布请求翻状态的这条）的切分块，
 * 全部写到 {@code target = current + 1}，Qdrant 与 ES 双写。**这里不推进纪元**：推纪元只由持锁的
 * 调用方（{@link IngestRunner} / 网关 {@code KnowledgePublishService}）在双写成功后做。
 * 单条写会让其余语料在精确 kb_epoch 过滤下于新纪元不可检索（v1.0.1 实测引用 5 → 0），
 * 因此 v1.1 起发布也走同一构建器。
 */
@Component
public class KnowledgeSnapshotIngest implements KnowledgePublishService.SnapshotPort,
        KnowledgePublishService.BatchSnapshotPort {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSnapshotIngest.class);
    private static final int BATCH = 25;

    private final EmbeddingClient embedding;
    private final QdrantRestClient qdrant;
    private final EsRestClient es;
    private final GatewayProperties properties;
    private final KnowledgeRevisionSource revisionSource;

    public KnowledgeSnapshotIngest(EmbeddingClient embedding, QdrantRestClient qdrant, EsRestClient es,
                                   GatewayProperties properties, KnowledgeRevisionSource revisionSource) {
        this.embedding = embedding;
        this.qdrant = qdrant;
        this.es = es;
        this.properties = properties;
        this.revisionSource = revisionSource;
    }

    /** 依赖缺失与代码缺陷要分开：前者给提示，后者才给堆栈。 */
    public static final class DependencyMissing extends RuntimeException {
        public DependencyMissing(String message) {
            super(message);
        }
    }

    /** 构建结果：计数供日志/证据，ruleId 集合供失败回滚，skippedRevisions 显式列出被跳过的未生效修订。 */
    public record Snapshot(int docs, int revisions, int chunks, List<String> ruleIds,
                           Map<String, Integer> scopeCounts, Map<String, Integer> intentCounts,
                           List<KnowledgeRevisionSource.SkippedRevision> skippedRevisions) {
    }

    /** 依赖探测，从 IngestRunner 原样迁入；发布与全量 ingest 共用同一份语义。 */
    public void probeDependenciesOrThrow() {
        try {
            embedding.embedWarmup("连通性探测");
        } catch (RuntimeException failure) {
            throw new DependencyMissing("本地向量模型不可用（" + properties.embedding().baseUrl() + " / "
                    + properties.embedding().model() + "）。请先启动 Ollama 并执行 ollama pull "
                    + properties.embedding().model() + "。");
        }
        try {
            if (!qdrant.ping()) {
                throw new DependencyMissing("Qdrant 无响应（" + properties.retrieval().qdrantUrl()
                        + "）。请先执行 docker compose up -d。");
            }
        } catch (RuntimeException failure) {
            throw new DependencyMissing("Qdrant 不可用（" + properties.retrieval().qdrantUrl() + "）："
                    + failure.getMessage());
        }
        try {
            es.ensureIndex(properties.retrieval().esIndex());
        } catch (RuntimeException failure) {
            throw new DependencyMissing("Elasticsearch 不可用（" + properties.retrieval().esUrl()
                    + "）。请先执行 docker compose up -d。");
        }
    }

    /**
     * 全量 ingest 入口：没有在途修订，直接委托 {@link #build(long, KnowledgeRevisionSource.Revision)}。
     */
    public Snapshot build(long target) {
        return build(target, (KnowledgeRevisionSource.Revision) null);
    }

    /**
     * 构建 target 纪元的完整快照并双写；不含 bump。修订拉取失败即中止，绝不降级成「只有文件语料」。
     *
     * <p>B19-SP / issue #28：只收录 source 筛选后的 EFFECTIVE + 历史 NULL 行；发布编排正在写的那条
     * 修订由 {@code inFlight} 显式传入（此时它仍是 PENDING，会被 source 归入 skipped），按 id 去重合并，
     * 并从 skipped 报告中移除，避免「在途修订被自己的过滤丢掉」和自相矛盾的跳过清单。
     */
    @Override
    public Snapshot build(long target, KnowledgeRevisionSource.Revision inFlight) {
        return build(target, inFlight == null ? List.of() : List.of(inFlight));
    }

    /**
     * AC-KB-1：整批上传发布/回滚共用的多在途修订重载。待生效批次的行此刻仍是 PENDING，
     * 必须显式并入快照；按 id 去重并从 skipped 清单移除，避免自己的过滤把刚发布的内容丢掉。
     */
    public Snapshot build(long target, List<KnowledgeRevisionSource.Revision> inFlight, Object... ignored) {
        Path dir = Path.of(properties.ingest().dir()).toAbsolutePath();
        if (!Files.isDirectory(dir)) {
            throw new DependencyMissing("政策语料目录不存在：" + dir + "。请在仓库根目录执行，"
                    + "或用 --shoppilot.ingest.dir=<路径> 指定。");
        }
        probeDependenciesOrThrow();

        // 修订先拉：失败即中止（抛 IllegalStateException），绝不"文件语料照常入库、修订下次再说"。
        KnowledgeRevisionSource.FetchResult fetched = revisionSource.fetchPublished();
        List<KnowledgeRevisionSource.Revision> revisions = new ArrayList<>(fetched.revisions());
        List<KnowledgeRevisionSource.SkippedRevision> skipped = new ArrayList<>(fetched.skipped());
        Set<String> included = new HashSet<>();
        for (KnowledgeRevisionSource.Revision existing : revisions) {
            included.add(existing.id());
        }
        if (inFlight != null) {
            for (KnowledgeRevisionSource.Revision pending : inFlight) {
                if (pending == null) {
                    continue;
                }
                skipped.removeIf(entry -> entry.id().equals(pending.id()));
                if (included.add(pending.id())) {
                    revisions.add(pending);
                }
            }
        }

        List<RuleChunk> chunks = new ArrayList<>();
        List<Path> docs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .forEach(docs::add);
        } catch (IOException failure) {
            throw new IllegalStateException("读取政策语料目录失败：" + dir + "：" + failure.getMessage(), failure);
        }
        for (Path doc : docs) {
            try {
                chunks.addAll(MarkdownChunker.chunk(doc, target));
            } catch (IOException failure) {
                throw new IllegalStateException("读取政策语料失败：" + doc + "：" + failure.getMessage(), failure);
            }
        }
        for (KnowledgeRevisionSource.Revision revision : revisions) {
            chunks.addAll(MarkdownChunker.chunk("rev-" + revision.id(), revision.body(),
                    Map.of("title", revision.title(), "intent", revision.intent(), "domain", revision.domain(),
                            "scope", revision.scope(), "tenant_id", revision.tenantId()),
                    target));
        }
        log.info("快照切分完成：文档 {} 篇，知识修订 {} 条（跳过未生效 {} 条：{}），规则块 {} 块，目标纪元 {}",
                docs.size(), revisions.size(), skipped.size(), skipped, chunks.size(), target);

        Map<String, Integer> scopeCounts = new TreeMap<>();
        Map<String, Integer> intentCounts = new TreeMap<>();
        List<String> ruleIds = new ArrayList<>();
        for (RuleChunk chunk : chunks) {
            ruleIds.add(chunk.ruleId());
        }
        try {
            List<QdrantRestClient.Point> points = new ArrayList<>();
            int embedded = 0;
            for (RuleChunk chunk : chunks) {
                float[] vector = embedding.embedWarmup(chunk.text());
                points.add(new QdrantRestClient.Point(qdrantPointId(chunk.ruleId()), vector, payload(chunk)));
                es.index(properties.retrieval().esIndex(), chunk.ruleId(), esDocument(chunk));
                scopeCounts.merge(chunk.scope(), 1, Integer::sum);
                intentCounts.merge(chunk.intent(), 1, Integer::sum);
                if (++embedded % BATCH == 0) {
                    qdrant.upsert(properties.retrieval().ruleCollection(), points);
                    points.clear();
                    log.info("快照已入库 {}/{} 块", embedded, chunks.size());
                }
            }
            if (!points.isEmpty()) {
                qdrant.upsert(properties.retrieval().ruleCollection(), points);
            }
        } catch (RuntimeException partialFailure) {
            // 两路写入已可能部分完成；按 target 纪元回滚，ruleIds 是本次快照的全部规则（契约 §3.1/§5 AC2）。
            try {
                rollback(target, ruleIds);
            } catch (RuntimeException rollbackFailure) {
                partialFailure.addSuppressed(rollbackFailure);
            }
            throw partialFailure;
        }
        return new Snapshot(docs.size(), revisions.size(), chunks.size(), ruleIds, scopeCounts, intentCounts,
                List.copyOf(skipped));
    }

    /**
     * 失败时按 target 纪元回滚两路：Qdrant 按 kb_epoch 整数过滤删除，ES 按 ruleId + kbEpoch 删除。
     * 任一失败直接抛出，由调用方标 rollback_pending（Forbidden 7：不静默吞掉回滚失败）。
     */
    @Override
    public void rollback(long target, List<String> ruleIds) {
        // kb_epoch 在 Qdrant 是 integer：等值条件必须给数字，字符串一条也删不掉。
        // 不能借用 mustFilter（按 Map<String,String> 收 keyword），因此在此直接拼 filter。
        Map<String, Object> filter = Map.of("must", List.of(
                Map.of("key", "kb_epoch", "match", Map.of("value", target))));
        qdrant.deleteByFilter(properties.retrieval().ruleCollection(), filter);
        es.deleteByRuleIds(properties.retrieval().esIndex(), ruleIds, target);
    }

    static String qdrantPointId(String ruleId) {
        return UUID.nameUUIDFromBytes(ruleId.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static Map<String, Object> payload(RuleChunk chunk) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("rule_id", chunk.ruleId());
        payload.put("source_doc", chunk.sourceDoc());
        payload.put("heading_path", chunk.headingPath());
        payload.put("title", chunk.title());
        payload.put("text", chunk.text());
        payload.put("rule_type", chunk.ruleType());
        payload.put("applicable_category", chunk.applicableCategory());
        payload.put("scope", chunk.scope());
        payload.put("tenant_id", chunk.tenantId());
        payload.put("intent", chunk.intent());
        payload.put("domain", chunk.domain().name());
        payload.put("effective_from", chunk.effectiveFrom());
        payload.put("kb_epoch", chunk.kbEpoch());
        return payload;
    }

    static Map<String, Object> esDocument(RuleChunk chunk) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("ruleId", chunk.ruleId());
        document.put("sourceDoc", chunk.sourceDoc());
        document.put("headingPath", chunk.headingPath());
        document.put("title", chunk.title());
        document.put("text", chunk.text());
        document.put("ruleType", chunk.ruleType());
        document.put("applicableCategory", chunk.applicableCategory());
        document.put("scope", chunk.scope());
        document.put("tenantId", chunk.tenantId());
        document.put("intent", chunk.intent());
        document.put("domain", chunk.domain().name());
        document.put("effectiveFrom", chunk.effectiveFrom());
        document.put("kbEpoch", chunk.kbEpoch());
        return document;
    }
}

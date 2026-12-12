package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.ingest.MarkdownChunker;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * B14-SP / ADR 0092：知识修订发布即生效的网关编排。
 *
 * <p>一次发布 = 一个纪元 = 买家下一次提问即可引用新条款。发布动作由 OpsController 先翻 biz-mock
 * 状态（DRAFT→PUBLISHED + PENDING），随后本服务在**同一请求内**做机械搬运：取分布式锁 →
 * 单条切分/向量化 → Qdrant + ES 双写(target) → 纪元原子推进 → 回报 EFFECTIVE / FAILED。
 *
 * <p>不变量（契约 §2.1 / §3.2）：所有会推纪元的路径共用 {@link #LOCK_KEY}；块写的
 * {@code kb_epoch} 与 bump 的 target 相同；{@code bumped != target} 不标记生效；同一修订只推一次
 * 纪元；任一写失败都回滚并落 FAILED，不静默吞错、不单写宣布生效。
 */
@Service
public class KnowledgePublishService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgePublishService.class);

    /** 单条发布与全量 ingest 共用的跨进程锁（契约 §3.2，固定键）。 */
    public static final String LOCK_KEY = "shoppilot:kb:publish:lock";
    private static final long LOCK_WAIT_SECONDS = 30L;
    /** 租约覆盖全量 ingest 的历史耗时（~32s，票 187 读数）；临界区内逐写检查持锁，过期即显式失败。 */
    private static final long LOCK_LEASE_SECONDS = 180L;

    private final RedissonClient redisson;
    private final KbEpoch kbEpoch;
    private final PublishStateClient publishState;
    private final Sink sink;

    /** 生产装配入口。类里另有测试缝构造器，两个构造器必须显式点名，否则 Spring 会去找无参构造。 */
    @org.springframework.beans.factory.annotation.Autowired
    public KnowledgePublishService(RedissonClient redisson, KbEpoch kbEpoch, PublishStateClient publishState,
                                   EmbeddingClient embedding, QdrantRestClient qdrant, EsRestClient es,
                                   GatewayProperties properties) {
        this(redisson, kbEpoch, publishState,
                new DefaultSink(embedding, qdrant, es,
                        properties.retrieval().ruleCollection(), properties.retrieval().esIndex()));
    }

    /** 测试缝：注入受控 Sink 模拟 ES / Qdrant 单路失败与回滚，不需真起向量库。 */
    KnowledgePublishService(RedissonClient redisson, KbEpoch kbEpoch, PublishStateClient publishState, Sink sink) {
        this.redisson = redisson;
        this.kbEpoch = kbEpoch;
        this.publishState = publishState;
        this.sink = sink;
    }

    /**
     * 发布编排：成功返回 EFFECTIVE 结果，任何失败落 FAILED 后抛错（由调用方决定 HTTP 口径）。
     *
     * <p>取锁超时、读取修订失败这类「还没开始写索引」的失败也必须回报 FAILED：biz-mock 在
     * 受理阶段已把行置为 PENDING，若网关这边只抛错不回报，行会永久停在 PENDING——重试入口
     * 只收 FAILED，用户再也发不出去（契约 §3.3 的状态表不允许有不可退出的 PENDING）。
     */
    public Outcome publish(String revisionId) {
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean acquired = false;
        long target = 0L;
        try {
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("发布锁 " + LOCK_KEY + " 获取超时，拒绝在不一致状态下写索引");
            }
            PublishStateClient.Revision revision = publishState.fetch(revisionId);
            target = kbEpoch.current() + 1;
            return runLocked(revision, target);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reportFailedQuietly(revisionId, target, "发布被中断");
            throw new IllegalStateException("发布被中断", interrupted);
        } catch (PublishAlreadyReported reported) {
            throw reported;
        } catch (RuntimeException failure) {
            reportFailedQuietly(revisionId, target, messageOf(failure));
            throw failure instanceof IllegalStateException illegal
                    ? illegal
                    : new IllegalStateException("知识修订发布失败：" + messageOf(failure), failure);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /** 已由 {@link #runLocked} 回报过 FAILED 的失败，外层不再重复回报。 */
    private static final class PublishAlreadyReported extends IllegalStateException {
        private PublishAlreadyReported(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * 尚未进入双写的失败（取锁超时 / 读取修订失败 / 中断）也要把行从 PENDING 推到 FAILED。
     * 回报本身失败只记错误日志，不覆盖原始失败——但绝不静默（Forbidden 7）。
     */
    private void reportFailedQuietly(String revisionId, long target, String error) {
        long current = kbEpoch.current();
        long reportedTarget = target > 0 ? target : current + 1;
        try {
            publishState.markFailed(revisionId, reportedTarget, current, error);
        } catch (RuntimeException reportingFailure) {
            log.error("修订 {} 的 FAILED 回报失败（行可能停在 PENDING，需人工核查）", revisionId, reportingFailure);
        }
    }

    private static String messageOf(Throwable failure) {
        return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
    }

    /**
     * 失败重试：复用原 id 与已记录的 publishTargetEpoch；若它已陈旧（< current+1），
     * 在锁内重算 target 并对两路做幂等 upsert，同一修订仍只 bump 一次（契约 §3.3 / AC4）。
     */
    public Outcome retry(String revisionId) {
        return publish(revisionId); // target 始终在锁内按 current()+1 现算，天然满足「陈旧则新纪元重写、只 bump 一次」
    }

    private Outcome runLocked(PublishStateClient.Revision revision, long target) {
        String id = revision.id();
        List<RuleChunk> chunks = MarkdownChunker.chunk(
                "rev-" + id, revision.body(),
                Map.of("title", revision.title(), "intent", revision.intent(),
                        "domain", revision.domain(), "scope", revision.scope(),
                        "tenant_id", revision.tenantId()),
                target);
        List<String> ruleIds = new ArrayList<>();
        for (RuleChunk chunk : chunks) {
            ruleIds.add(chunk.ruleId());
        }
        boolean qdrantWritten = false;
        try {
            ensureHeld();
            List<QdrantRestClient.Point> points = new ArrayList<>();
            for (RuleChunk chunk : chunks) {
                points.add(new QdrantRestClient.Point(qdrantPointId(chunk.ruleId()), sink.embed(chunk.text()),
                        payload(chunk)));
            }
            sink.upsertQdrant(points);
            qdrantWritten = true;

            ensureHeld();
            for (RuleChunk chunk : chunks) {
                sink.indexEs(chunk.ruleId(), esDocument(chunk));
            }

            ensureHeld();
            long bumped = kbEpoch.bumpTo(target);
            publishState.markEffective(id, target, bumped);
            log.info("知识修订 {} 生效：target={} kbEpoch={} blocks={}", id, target, bumped, chunks.size());
            return new Outcome(true, id, target, bumped, ruleIds, null);
        } catch (RuntimeException failure) {
            String error = messageOf(failure);
            String rollbackError = null;
            if (qdrantWritten) {
                try {
                    sink.rollbackQdrant(id, target);
                } catch (RuntimeException rollbackFailure) {
                    rollbackError = "; rollback_pending=" + messageOf(rollbackFailure);
                    log.error("修订 {} 的 Qdrant 回滚失败，标记 rollback_pending", id, rollbackFailure);
                }
            }
            try {
                publishState.markFailed(id, target, kbEpoch.current(),
                        rollbackError == null ? error : error + rollbackError);
            } catch (RuntimeException auditFailure) {
                // 回报失败本身不能再吞：审计写失败必须可见（Forbidden 7）。原失败照抛，带两条原因。
                log.error("修订 {} 回报 FAILED 也失败（审计不可静默丢失）", id, auditFailure);
                throw new PublishAlreadyReported("发布失败且回报失败也失败：" + error + " / "
                        + messageOf(auditFailure), failure);
            }
            log.warn("知识修订 {} 发布失败（已回滚、纪元不变）：{}", id, error);
            throw new PublishAlreadyReported("知识修订发布失败：" + error, failure);
        }
    }

    private void ensureHeld() {
        // 租约过期后继续写会让「写块 ⇒ 纪元 == target」失效：每步前都核对仍持锁。
        RLock lock = redisson.getLock(LOCK_KEY);
        if (!lock.isHeldByCurrentThread()) {
            throw new IllegalStateException("发布锁租约已失，拒绝继续写索引");
        }
    }

    private static String qdrantPointId(String ruleId) {
        return java.util.UUID.nameUUIDFromBytes(ruleId.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static Map<String, Object> payload(RuleChunk chunk) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("rule_id", chunk.ruleId());
        p.put("source_doc", chunk.sourceDoc());
        p.put("heading_path", chunk.headingPath());
        p.put("title", chunk.title());
        p.put("text", chunk.text());
        p.put("rule_type", chunk.ruleType());
        p.put("applicable_category", chunk.applicableCategory());
        p.put("scope", chunk.scope());
        p.put("tenant_id", chunk.tenantId());
        p.put("intent", chunk.intent());
        p.put("domain", chunk.domain().name());
        p.put("effective_from", chunk.effectiveFrom());
        p.put("kb_epoch", chunk.kbEpoch());
        return p;
    }

    private static Map<String, Object> esDocument(RuleChunk chunk) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("ruleId", chunk.ruleId());
        d.put("sourceDoc", chunk.sourceDoc());
        d.put("headingPath", chunk.headingPath());
        d.put("title", chunk.title());
        d.put("text", chunk.text());
        d.put("ruleType", chunk.ruleType());
        d.put("applicableCategory", chunk.applicableCategory());
        d.put("scope", chunk.scope());
        d.put("tenantId", chunk.tenantId());
        d.put("intent", chunk.intent());
        d.put("domain", chunk.domain().name());
        d.put("effectiveFrom", chunk.effectiveFrom());
        d.put("kbEpoch", chunk.kbEpoch());
        return d;
    }

    /** 发布结果，供 OpsController 计数与审计面板读取。 */
    public record Outcome(boolean effective, String revisionId, long targetEpoch, long kbEpoch,
                          List<String> ruleIds, String error) {
    }

    /** 索引写入缝：默认实现复用现成的 EmbeddingClient / QdrantRestClient / EsRestClient，不改它们。 */
    interface Sink {
        float[] embed(String text);

        void upsertQdrant(List<QdrantRestClient.Point> points);

        void indexEs(String ruleId, Map<String, Object> document);

        void rollbackQdrant(String revisionId, long target);
    }

    private static final class DefaultSink implements Sink {
        private final EmbeddingClient embedding;
        private final QdrantRestClient qdrant;
        private final EsRestClient es;
        private final String ruleCollection;
        private final String esIndex;

        DefaultSink(EmbeddingClient embedding, QdrantRestClient qdrant, EsRestClient es,
                    String ruleCollection, String esIndex) {
            this.embedding = embedding;
            this.qdrant = qdrant;
            this.es = es;
            this.ruleCollection = ruleCollection;
            this.esIndex = esIndex;
        }

        @Override
        public float[] embed(String text) {
            return embedding.embedWarmup(text);
        }

        @Override
        public void upsertQdrant(List<QdrantRestClient.Point> points) {
            qdrant.upsert(ruleCollection, points);
        }

        @Override
        public void indexEs(String ruleId, Map<String, Object> document) {
            es.index(esIndex, ruleId, document);
        }

        @Override
        public void rollbackQdrant(String revisionId, long target) {
            // kb_epoch 在 Qdrant 是 integer：等值条件必须给数字，给字符串会一条也删不掉。
            // 这里不能借用 mustFilter（它按 keyword/字符串口径收 Map<String,String>），
            // 所以在本类内直接拼 filter，QdrantRestClient 保持契约 §4.2 的「不改」。
            Map<String, Object> filter = Map.of("must", List.of(
                    Map.of("key", "source_doc", "match", Map.of("value", "rev-" + revisionId)),
                    Map.of("key", "kb_epoch", "match", Map.of("value", target))));
            qdrant.deleteByFilter(ruleCollection, filter);
        }
    }
}

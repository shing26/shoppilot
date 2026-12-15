package com.shoppilot.gateway.ingest;

import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.knowledge.EmbeddingClient;
import com.shoppilot.gateway.knowledge.EsRestClient;
import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import com.shoppilot.gateway.knowledge.PublishStateClient;
import com.shoppilot.gateway.knowledge.QdrantRestClient;
import com.shoppilot.gateway.knowledge.RuleChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092 / AC3：单条发布与全量 ingest 争同一把跨进程锁。
 *
 * <p>用一把真实的 {@link ReentrantLock} 冒充 Redisson 的可重入锁，两个线程各跑 N 轮：
 * 断言 ① 任一时刻最多一个持锁者；② 两者都向 {@code shoppilot:kb:publish:lock} 取锁；
 * ③ 结束时已生效修订的每个块在 Qdrant 与 ES 两侧的 {@code kb_epoch} 都等于当前纪元
 * （不存在「块写了、纪元越过后不可见」）。0 外部服务、0 token。
 */
class IngestRunnerPublishRaceTest {

    private static final String REVISION_ID = "KR-race-1";
    private static final int ROUNDS = 6;

    @Test
    @DisplayName("发布与 ingest 串行共用一把锁；落盘块与当前纪元一致，无不可见块")
    void publishAndIngestSerializeOnOneLock(@TempDir Path corpus) throws Exception {
        Files.writeString(corpus.resolve("return-race.md"), """
                ## 退货时效
                买家签收后七天内可申请无理由退货，生鲜类目按平台规则另行处理，本店不额外加收手续费。
                退货审核通过后原路退回，到账时间以支付渠道为准，通常不超过三个工作日。
                """);

        // ---- Redisson 测试缝：一把真锁 + 持锁计数 -------------------------------------
        ReentrantLock mutex = new ReentrantLock(true);
        AtomicInteger holders = new AtomicInteger();
        AtomicInteger maxHolders = new AtomicInteger();
        Set<String> lockCallers = ConcurrentHashMap.newKeySet();
        RedissonClient redisson = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenAnswer(call -> {
            lockCallers.add(Thread.currentThread().getName());
            return lock;
        });
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenAnswer(call -> {
            long wait = call.getArgument(0);
            TimeUnit unit = call.getArgument(2);
            boolean acquired = mutex.tryLock(wait, unit);
            if (acquired) {
                maxHolders.accumulateAndGet(holders.incrementAndGet(), Math::max);
            }
            return acquired;
        });
        when(lock.isHeldByCurrentThread()).thenAnswer(call -> mutex.isHeldByCurrentThread());
        doAnswer(call -> {
            holders.decrementAndGet();
            mutex.unlock();
            return null;
        }).when(lock).unlock();

        // ---- Redis 测试缝：原子计数器冒充 INCR ---------------------------------------
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        AtomicLong remote = new AtomicLong(1L);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KbEpoch.REDIS_KEY)).thenAnswer(call -> String.valueOf(remote.get()));
        when(values.increment(KbEpoch.REDIS_KEY)).thenAnswer(call -> remote.incrementAndGet());
        KbEpoch kbEpoch = new KbEpoch(redis);

        // ---- 两路存储测试缝：记录每个 ruleId 的最近一次 kb_epoch ----------------------
        Map<String, Long> esLastEpoch = new ConcurrentHashMap<>();
        Map<String, Long> qdrantLastEpoch = new ConcurrentHashMap<>();
        EmbeddingClient embedding = mock(EmbeddingClient.class);
        when(embedding.embedWarmup(anyString())).thenReturn(new float[8]);
        QdrantRestClient qdrant = mock(QdrantRestClient.class);
        when(qdrant.ping()).thenReturn(true);
        doAnswer(call -> {
            List<QdrantRestClient.Point> points = call.getArgument(1);
            for (QdrantRestClient.Point point : points) {
                qdrantLastEpoch.put(String.valueOf(point.payload().get("rule_id")),
                        ((Number) point.payload().get("kb_epoch")).longValue());
            }
            return null;
        }).when(qdrant).upsert(anyString(), any());
        EsRestClient es = mock(EsRestClient.class);
        doAnswer(call -> {
            String ruleId = call.getArgument(1);
            Map<String, Object> document = call.getArgument(2);
            esLastEpoch.put(ruleId, ((Number) document.get("kbEpoch")).longValue());
            return null;
        }).when(es).index(anyString(), anyString(), any());

        GatewayProperties properties = mock(GatewayProperties.class);
        when(properties.ingest()).thenReturn(new GatewayProperties.Ingest(corpus.toString()));
        when(properties.retrieval()).thenReturn(new GatewayProperties.Retrieval(
                "http://127.0.0.1:6333", "http://127.0.0.1:9200", "rules", "answer_cache",
                "policy_rules", 10, 10, 5, 60));
        KnowledgeRevisionSource source = mock(KnowledgeRevisionSource.class);
        when(source.fetchPublished()).thenReturn(new KnowledgeRevisionSource.FetchResult(List.of(
                new KnowledgeRevisionSource.Revision(
                        REVISION_ID, "T001", "fb-1", "生鲜破损理赔补充",
                        "## 破损理赔\n\n签收后 48 小时内拍照可申请全额理赔，本店按 48 小时受理，超出时限的按平台规则处理。",
                        "POLICY_FRESH", "ECOMMERCE", "SHOP", "EFFECTIVE")), List.of()));
        KnowledgeSnapshotIngest snapshot = new KnowledgeSnapshotIngest(embedding, qdrant, es, properties, source);
        IngestRunner runner = new IngestRunner(kbEpoch, snapshot,
                mock(org.springframework.context.ConfigurableApplicationContext.class), redisson);

        PublishStateClient state = mock(PublishStateClient.class);
        when(state.fetch(REVISION_ID)).thenReturn(new PublishStateClient.Revision(
                REVISION_ID, "T001", "生鲜破损理赔补充",
                "## 破损理赔\n\n签收后 48 小时内拍照可申请全额理赔，本店按 48 小时受理，超出时限的按平台规则处理。",
                "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING", null));
        KnowledgePublishService publisher = new KnowledgePublishService(
                redisson, kbEpoch, state, snapshot);

        // ---- 同时起跑：ingest 线程与 publish 线程各 N 轮 -----------------------------
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> ingestLoop = pool.submit(() -> {
                Thread.currentThread().setName("ingest-race");
                await(start);
                for (int i = 0; i < ROUNDS; i++) {
                    runner.ingest();
                }
                return null;
            });
            Future<?> publishLoop = pool.submit(() -> {
                Thread.currentThread().setName("publish-race");
                await(start);
                for (int i = 0; i < ROUNDS; i++) {
                    publisher.publish(REVISION_ID);
                }
                return null;
            });
            start.countDown();
            ingestLoop.get(60, TimeUnit.SECONDS);
            publishLoop.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(maxHolders.get()).as("任一时刻最多一个持有 shoppilot:kb:publish:lock 的写者").isEqualTo(1);
        assertThat(lockCallers).as("发布与 ingest 都向同一把锁取锁")
                .contains("publish-race", "ingest-race");
        verify(redisson, org.mockito.Mockito.atLeast(2)).getLock(eq(KnowledgePublishService.LOCK_KEY));
        verify(state, never()).markFailed(anyString(), anyLong(), anyLong(), anyString());

        // 两路存储对每个块的最近一次写入完全一致（双写不劈叉）。
        assertThat(esLastEpoch).isEqualTo(qdrantLastEpoch);

        // 已生效修订的每个块在两侧都等于当前纪元：不存在「块写了但被纪越过而不可见」。
        long current = kbEpoch.current();
        List<RuleChunk> revisionChunks = MarkdownChunker.chunk("rev-" + REVISION_ID,
                "## 破损理赔\n\n签收后 48 小时内拍照可申请全额理赔，本店按 48 小时受理，超出时限的按平台规则处理。",
                Map.of("title", "生鲜破损理赔补充", "intent", "POLICY_FRESH", "domain", "ECOMMERCE",
                        "scope", "SHOP", "tenant_id", "T001"),
                0L);
        assertThat(revisionChunks).isNotEmpty();
        for (RuleChunk chunk : revisionChunks) {
            assertThat(esLastEpoch).containsEntry(chunk.ruleId(), current);
            assertThat(qdrantLastEpoch).containsEntry(chunk.ruleId(), current);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("并发用例被中断", interrupted);
        }
    }
}

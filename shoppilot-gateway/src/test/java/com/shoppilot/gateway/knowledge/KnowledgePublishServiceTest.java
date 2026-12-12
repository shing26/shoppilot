package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.identity.TenantContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092：发布即生效编排的机器证据（AC1–AC4 的机制层）。
 *
 * <p>用受控 Sink + mock Redisson/StringRedisTemplate 钉住四条不变量：
 * ① 双写一致（Qdrant + ES 同 ruleId 集、同 target）；② ES 失败回滚 Qdrant 且纪元不变；
 * ③ Qdrant 失败两路无新块；④ bumped != target 不标记 EFFECTIVE。
 * 全部 0 token、0 外部服务。
 */
class KnowledgePublishServiceTest {

    private static final String TENANT = "T001";
    private static final String REVISION_ID = "KR-test-1";
    private static final String BODY = """
            ## 破损理赔补充
            签收后 48 小时内拍照可申请全额理赔，本店按 48 小时受理，超出时限的按平台规则处理。
            这条条款由人工复核后附稿，正文原样进入检索语料，系统不生成也不润色。
            """;

    private RedissonClient redisson;
    private RLock lock;
    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;
    private KbEpoch kbEpoch;

    private FakeSink sink;
    private PublishStateClient state;
    private KnowledgePublishService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        TenantContext.set(new TenantContext.Identity(TENANT, "C001", "conv-publish"));
        redisson = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        // 纪元当前值 4，target = 5；INCR 返回 5
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn("4");
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(5L);
        kbEpoch = new KbEpoch(redis);

        sink = new FakeSink();
        state = mock(PublishStateClient.class);
        when(state.fetch(REVISION_ID)).thenReturn(new PublishStateClient.Revision(
                REVISION_ID, TENANT, "破损理赔补充", BODY, "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING", null));
        service = new KnowledgePublishService(redisson, kbEpoch, state, sink);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("AC1/AC2：双写一致——Qdrant 与 ES 同 ruleId 集、kb_epoch=target，纪元恰好 +1，EFFECTIVE")
    void publishWritesBothStoresAndBumpsOnce() throws Exception {
        KnowledgePublishService.Outcome outcome = service.publish(REVISION_ID);

        assertThat(outcome.effective()).isTrue();
        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(outcome.kbEpoch()).isEqualTo(5L);
        assertThat(sink.qdrantEpochs).isNotEmpty().containsOnly(5L);
        assertThat(sink.esEpochs).isEqualTo(sink.qdrantEpochs); // 两路块数与 epoch 逐一相等
        assertThat(sink.qdrantRuleIds).isNotEmpty().isEqualTo(sink.esRuleIds);
        assertThat(kbEpoch.current()).isEqualTo(5L);
        verify(state).markEffective(eq(REVISION_ID), eq(5L), eq(5L));
        verify(state, org.mockito.Mockito.never()).markFailed(anyString(), anyLong(), anyLong(), anyString());
        verify(lock).tryLock(anyLong(), anyLong(), any(TimeUnit.class));
    }

    @Test
    @DisplayName("AC2：ES 失败 → Qdrant 本次点被删除、纪元不变、FAILED（不吞失败）")
    void esFailureRollsBackQdrantAndDoesNotBump() {
        sink.failEs = true;

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        assertThat(sink.rollbackCalled).isTrue();
        assertThat(sink.qdrantUpserts).hasSize(1);
        assertThat(sink.esIndexes).isEmpty();
        assertThat(kbEpoch.current()).isEqualTo(4L); // bump 从未发生
        verify(values, org.mockito.Mockito.never()).increment(KbEpoch.REDIS_KEY);
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), org.mockito.ArgumentMatchers.contains("ES 索引失败"));
        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("AC2：Qdrant 失败 → 两路均无新块、纪元不变、FAILED")
    void qdrantFailureLeavesNoWritesAndDoesNotBump() {
        sink.failQdrant = true;

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        assertThat(sink.qdrantUpserts).isEmpty();
        assertThat(sink.esIndexes).isEmpty();
        assertThat(sink.rollbackCalled).isFalse(); // 没写就不用回滚
        assertThat(kbEpoch.current()).isEqualTo(4L);
        verify(values, org.mockito.Mockito.never()).increment(KbEpoch.REDIS_KEY);
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), anyString());
    }

    @Test
    @DisplayName("AC3：bumped != target → 不标记 EFFECTIVE、不写 EFFECTIVE 审计，FAILED")
    void epochMismatchFailsWithoutEffective() {
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(9L); // 别的路径先把纪元推到了 9

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(9L), org.mockito.ArgumentMatchers.contains("与目标 5 不一致"));
    }

    @Test
    @DisplayName("AC4：FAILED 重试复用原 id，成功时恰好一次 bump；陈旧纪元下按 current+1 重写")
    void retryFromFailedSucceedsWithOneBump() {
        sink.failEs = true;
        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);
        assertThat(kbEpoch.current()).isEqualTo(4L);

        sink.failEs = false;
        KnowledgePublishService.Outcome outcome = service.retry(REVISION_ID);

        assertThat(outcome.effective()).isTrue();
        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(kbEpoch.current()).isEqualTo(5L);
        verify(values, org.mockito.Mockito.times(1)).increment(KbEpoch.REDIS_KEY);
    }

    @Test
    @DisplayName("AC5/AC6：精确子串——写入 ES 的 text 含发布条款原文")
    void writtenTextContainsRevisionBody() {
        service.publish(REVISION_ID);

        assertThat(sink.esTexts).isNotEmpty();
        assertThat(String.join("\n", sink.esTexts)).contains("按 48 小时受理");
    }

    @Test
    @DisplayName("AC4：取锁超时也回报 FAILED，不让行永久停在 PENDING（可重试）")
    void lockTimeoutReportsFailedInsteadOfStuckPending() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), org.mockito.ArgumentMatchers.contains("获取超时"));
        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
        assertThat(sink.qdrantUpserts).isEmpty();
        assertThat(kbEpoch.current()).isEqualTo(4L);
    }

    @Test
    @DisplayName("AC4：锁内读修订失败也回报 FAILED（404/下游抖动都不留 PENDING 死行）")
    void fetchFailureReportsFailed() throws Exception {
        when(state.fetch(REVISION_ID)).thenThrow(new IllegalStateException("修订不存在或不属于本店（404）"));

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), org.mockito.ArgumentMatchers.contains("404"));
        assertThat(sink.qdrantUpserts).isEmpty();
    }

    @Test
    @DisplayName("AC3：租约失效后拒绝继续写（逐写检查持锁）")
    void leaseLostRefusesToWrite() throws Exception {
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);
        assertThat(sink.qdrantUpserts).isEmpty();
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), anyString());
    }

    // ---- 测试替身 -------------------------------------------------------------

    private static final class FakeSink implements KnowledgePublishService.Sink {
        boolean failEs;
        boolean failQdrant;
        boolean rollbackCalled;
        final List<Long> qdrantEpochs = new ArrayList<>();
        final List<Long> esEpochs = new ArrayList<>();
        final List<String> qdrantRuleIds = new ArrayList<>();
        final List<String> esRuleIds = new ArrayList<>();
        final List<String> esTexts = new ArrayList<>();
        final List<List<QdrantRestClient.Point>> qdrantUpserts = new ArrayList<>();
        final List<String> esIndexes = new ArrayList<>();

        @Override
        public float[] embed(String text) {
            return new float[8];
        }

        @Override
        public void upsertQdrant(List<QdrantRestClient.Point> points) {
            if (failQdrant) throw new IllegalStateException("Qdrant 写入失败（测试 seam）");
            qdrantUpserts.add(points);
            for (QdrantRestClient.Point p : points) {
                qdrantRuleIds.add(String.valueOf(p.payload().get("rule_id")));
                qdrantEpochs.add(((Number) p.payload().get("kb_epoch")).longValue());
            }
        }

        @Override
        public void indexEs(String ruleId, Map<String, Object> document) {
            if (failEs) throw new IllegalStateException("ES 索引失败（测试 seam）");
            esIndexes.add(ruleId);
            esRuleIds.add(ruleId);
            esEpochs.add(((Number) document.get("kbEpoch")).longValue());
            esTexts.add(String.valueOf(document.get("text")));
        }

        @Override
        public void rollbackQdrant(String revisionId, long target) {
            rollbackCalled = true;
        }
    }
}

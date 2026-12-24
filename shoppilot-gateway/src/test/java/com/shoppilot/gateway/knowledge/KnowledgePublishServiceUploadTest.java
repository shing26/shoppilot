package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.ingest.KnowledgeRevisionSource;
import com.shoppilot.gateway.ingest.KnowledgeSnapshotIngest;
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
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** AC-KB-1：整批发布/回滚的锁、纪元、快照和失败恢复不变量。 */
class KnowledgePublishServiceUploadTest {

    private static final String BATCH = "u-test-batch.md";

    private RedissonClient redisson;
    private RLock lock;
    private KbEpoch kbEpoch;
    private PublishStateClient state;
    private FakeBatchSnapshot snapshot;
    private KnowledgePublishService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        TenantContext.set(new TenantContext.Identity("T001", "C001", "conv-upload"));
        redisson = mock(RedissonClient.class);
        lock = mock(RLock.class);
        when(redisson.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(KbEpoch.REDIS_KEY)).thenReturn("4");
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(5L);
        kbEpoch = new KbEpoch(redis);

        state = mock(PublishStateClient.class);
        snapshot = new FakeBatchSnapshot();
        service = new KnowledgePublishService(redisson, kbEpoch, state, null, snapshot);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("整批成功：两个 PENDING 条目一起进快照，只推一次纪元，整批标记 EFFECTIVE")
    void publishesWholeBatchAndBumpsOnce() throws Exception {
        when(state.fetchUpload(BATCH)).thenReturn(batch("PENDING", "PENDING"));

        KnowledgePublishService.Outcome outcome = service.publishUpload(BATCH);

        assertThat(outcome.effective()).isTrue();
        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(outcome.kbEpoch()).isEqualTo(5L);
        assertThat(snapshot.inFlightIds).containsExactly("KU-1", "KU-2");
        assertThat(snapshot.buildTargets).containsExactly(5L);
        assertThat(kbEpoch.current()).isEqualTo(5L);
        verify(state).markUploadEffective(BATCH, 5L, 5L);
        verify(state, never()).markUploadFailed(anyString(), anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("整批快照失败：target 回滚、纪元不变、整批 FAILED，可复用原批次重试")
    void failedBatchPublishRollsBackAndMarksFailed() {
        when(state.fetchUpload(BATCH)).thenReturn(batch("PENDING", "PENDING"));
        snapshot.failBuild = true;

        assertThatThrownBy(() -> service.publishUpload(BATCH)).isInstanceOf(IllegalStateException.class);

        assertThat(snapshot.rollbackTargets).containsExactly(5L);
        assertThat(snapshot.rollbackRuleIds).containsExactly(List.of());
        assertThat(kbEpoch.current()).isEqualTo(4L);
        verify(state).markUploadFailed(eq(BATCH), eq(5L), eq(4L), contains("ES 写入失败"));
        verify(state, never()).markUploadEffective(anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("取锁超时：PENDING 批次立即回报 FAILED，不留不可重试的死状态")
    void lockTimeoutReportsBatchFailed() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        assertThatThrownBy(() -> service.publishUpload(BATCH)).isInstanceOf(IllegalStateException.class);

        verify(state).markUploadFailed(eq(BATCH), eq(5L), eq(4L), contains("获取超时"));
        assertThat(snapshot.buildTargets).isEmpty();
        assertThat(kbEpoch.current()).isEqualTo(4L);
    }

    @Test
    @DisplayName("整批回滚成功：只重建其余有效内容，推进新纪元并标记 ROLLED_BACK")
    void rollsBackWholeBatchToNewEpochWithoutInFlight() {
        when(state.fetchUpload(BATCH)).thenReturn(batch("ROLLING_BACK", "ROLLING_BACK"));

        KnowledgePublishService.Outcome outcome = service.rollbackUpload(BATCH);

        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(outcome.kbEpoch()).isEqualTo(5L);
        assertThat(snapshot.inFlightIds).isEmpty();
        assertThat(snapshot.buildTargets).containsExactly(5L);
        verify(state).markUploadRolledBack(BATCH, 5L, 5L);
        verify(state, never()).markUploadRollbackFailed(anyString(), anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("整批回滚失败：清理 target、纪元不变，并恢复整批 EFFECTIVE")
    void failedRollbackRestoresEffective() {
        when(state.fetchUpload(BATCH)).thenReturn(batch("ROLLING_BACK", "ROLLING_BACK"));
        snapshot.failBuild = true;

        assertThatThrownBy(() -> service.rollbackUpload(BATCH)).isInstanceOf(IllegalStateException.class);

        assertThat(snapshot.rollbackTargets).containsExactly(5L);
        assertThat(kbEpoch.current()).isEqualTo(4L);
        verify(state).markUploadRollbackFailed(eq(BATCH), eq(5L), eq(4L), contains("ES 写入失败"));
        verify(state, never()).markUploadRolledBack(anyString(), anyLong(), anyLong());
    }

    private static PublishStateClient.UploadBatch batch(String firstState, String secondState) {
        return new PublishStateClient.UploadBatch(BATCH, firstState, List.of(
                new PublishStateClient.UploadEntry("KU-1", "批次条款一", "## 条款一\n批次一正文。",
                        "POLICY_RETURN", "ECOMMERCE", "SHOP", firstState, null),
                new PublishStateClient.UploadEntry("KU-2", "批次条款二",
                        "## 条款二\n批次二正文。", "POLICY_RETURN", "ECOMMERCE", "SHOP",
                        secondState, null)));
    }

    private static final class FakeBatchSnapshot implements KnowledgePublishService.BatchSnapshotPort {
        boolean failBuild;
        final List<Long> buildTargets = new ArrayList<>();
        final List<String> inFlightIds = new ArrayList<>();
        final List<Long> rollbackTargets = new ArrayList<>();
        final List<List<String>> rollbackRuleIds = new ArrayList<>();
        private final KnowledgeSnapshotIngest.Snapshot result = new KnowledgeSnapshotIngest.Snapshot(
                1, 2, 2, List.of("rule-1", "rule-2"), Map.of("SHOP", 2),
                Map.of("POLICY_RETURN", 2), List.of());

        @Override
        public KnowledgeSnapshotIngest.Snapshot build(long target, List<KnowledgeRevisionSource.Revision> inFlight,
                                                     Object... ignored) {
            buildTargets.add(target);
            inFlightIds.addAll(inFlight.stream().map(KnowledgeRevisionSource.Revision::id).toList());
            if (failBuild) {
                throw new IllegalStateException("ES 写入失败（测试 seam）");
            }
            return result;
        }

        @Override
        public void rollback(long target, List<String> ruleIds) {
            rollbackTargets.add(target);
            rollbackRuleIds.add(List.copyOf(ruleIds));
        }
    }
}

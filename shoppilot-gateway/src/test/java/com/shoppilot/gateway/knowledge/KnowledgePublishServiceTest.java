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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B14-SP / ADR 0092 v1.1：发布改为新纪元完整快照重建的机器证据（AC1–AC4 机制层）。
 *
 * <p>用受控 SnapshotPort + mock Redisson/StringRedisTemplate 钉住四条不变量：
 * ① 发布只调用共享快照构建器一次（不再单条切分）；② ES 失败回滚两路 target 块且纪元不变；
 * ③ bumped != target 不标记 EFFECTIVE；④ 失败重试原 id 只 bump 一次。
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

    private FakeSnapshot snapshot;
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

        snapshot = new FakeSnapshot();
        state = mock(PublishStateClient.class);
        when(state.fetch(REVISION_ID)).thenReturn(new PublishStateClient.Revision(
                REVISION_ID, TENANT, "破损理赔补充", BODY, "POLICY_FRESH", "ECOMMERCE", "SHOP", "PENDING", null));
        service = new KnowledgePublishService(redisson, kbEpoch, state, snapshot);
    }

    @AfterEach
    void clear() {
        TenantContext.clear();
    }

    @Test
    @DisplayName("AC1/AC2/AC6：发布调用共享快照构建器（target 纪元完整快照），不保留单条写分支")
    void publishUsesSnapshotBuilderOnce() throws Exception {
        KnowledgePublishService.Outcome outcome = service.publish(REVISION_ID);

        assertThat(outcome.effective()).isTrue();
        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(outcome.kbEpoch()).isEqualTo(5L);
        assertThat(snapshot.buildTargets).containsExactly(5L);
        assertThat(snapshot.inFlightIds).containsExactly(REVISION_ID);
        assertThat(outcome.ruleIds()).isEqualTo(snapshot.result.ruleIds());
        assertThat(snapshot.rollbackTargets).isEmpty();
        assertThat(kbEpoch.current()).isEqualTo(5L);
        verify(state).markEffective(eq(REVISION_ID), eq(5L), eq(5L));
        verify(state, org.mockito.Mockito.never()).markFailed(anyString(), anyLong(), anyLong(), anyString());
        verify(lock).tryLock(anyLong(), anyLong(), any(TimeUnit.class));
    }

    @Test
    @DisplayName("AC2：快照构建 ES 失败 → 按 target 回滚两路、纪元不变、FAILED（不吞失败）")
    void esFailureRollsBackSnapshotAndDoesNotBump() {
        snapshot.failBuild = true;

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        assertThat(snapshot.rollbackTargets).contains(5L);
        assertThat(snapshot.rollbackRuleIds).contains(List.of("rule-file", "rule-rev"));
        assertThat(kbEpoch.current()).isEqualTo(4L);
        verify(values, org.mockito.Mockito.never()).increment(KbEpoch.REDIS_KEY);
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), org.mockito.ArgumentMatchers.contains("ES 索引失败"));
        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("AC2：Qdrant 失败 → 两路无 target 新块，回滚仍执行，纪元不变、FAILED")
    void qdrantFailureRollsBackAndDoesNotBump() {
        snapshot.failQdrant = true;

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        assertThat(snapshot.buildTargets).containsExactly(5L);
        assertThat(snapshot.rollbackTargets).contains(5L);
        assertThat(kbEpoch.current()).isEqualTo(4L);
        verify(values, org.mockito.Mockito.never()).increment(KbEpoch.REDIS_KEY);
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), anyString());
    }

    @Test
    @DisplayName("AC2：回滚本身失败 → FAILED 错误带 rollback_pending，不静默吞掉")
    void rollbackFailureMarksRollbackPending() {
        snapshot.failBuild = true;
        snapshot.failRollback = true;

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L),
                org.mockito.ArgumentMatchers.contains("rollback_pending"));
    }

    @Test
    @DisplayName("AC3：bumped != target → 不标记 EFFECTIVE、不写 EFFECTIVE 审计，FAILED")
    void epochMismatchFailsWithoutEffective() {
        when(values.increment(KbEpoch.REDIS_KEY)).thenReturn(9L); // 别的路径先把纪元推到了 9

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(9L),
                org.mockito.ArgumentMatchers.contains("与目标 5 不一致"));
        assertThat(snapshot.rollbackTargets).contains(5L);
    }

    @Test
    @DisplayName("AC4：FAILED 重试复用原 id，成功时恰好一次 bump；陈旧纪元下按 current+1 重建完整快照")
    void retryFromFailedSucceedsWithOneBump() {
        snapshot.failBuild = true;
        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);
        assertThat(kbEpoch.current()).isEqualTo(4L);

        snapshot.failBuild = false;
        KnowledgePublishService.Outcome outcome = service.retry(REVISION_ID);

        assertThat(outcome.effective()).isTrue();
        assertThat(outcome.targetEpoch()).isEqualTo(5L);
        assertThat(kbEpoch.current()).isEqualTo(5L);
        assertThat(snapshot.buildTargets).containsExactly(5L, 5L);
        verify(values, org.mockito.Mockito.times(1)).increment(KbEpoch.REDIS_KEY);
    }

    @Test
    @DisplayName("AC4：取锁超时也回报 FAILED，不让行永久停在 PENDING（可重试）")
    void lockTimeoutReportsFailedInsteadOfStuckPending() throws Exception {
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(false);

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L),
                org.mockito.ArgumentMatchers.contains("获取超时"));
        verify(state, org.mockito.Mockito.never()).markEffective(anyString(), anyLong(), anyLong());
        assertThat(snapshot.buildTargets).isEmpty();
        assertThat(kbEpoch.current()).isEqualTo(4L);
    }

    @Test
    @DisplayName("AC4：锁内读修订失败也回报 FAILED（404/下游抖动都不留 PENDING 死行）")
    void fetchFailureReportsFailed() throws Exception {
        when(state.fetch(REVISION_ID)).thenThrow(new IllegalStateException("修订不存在或不属于本店（404）"));

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);

        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L),
                org.mockito.ArgumentMatchers.contains("404"));
        assertThat(snapshot.buildTargets).isEmpty();
    }

    @Test
    @DisplayName("AC3：租约失效后拒绝写快照（逐写检查持锁）")
    void leaseLostRefusesToWrite() throws Exception {
        when(lock.isHeldByCurrentThread()).thenReturn(false);

        assertThatThrownBy(() -> service.publish(REVISION_ID)).isInstanceOf(IllegalStateException.class);
        assertThat(snapshot.buildTargets).isEmpty();
        verify(state).markFailed(eq(REVISION_ID), eq(5L), eq(4L), anyString());
    }

    // ---- 测试替身 -------------------------------------------------------------

    private static final class FakeSnapshot implements KnowledgePublishService.SnapshotPort {
        boolean failBuild;
        boolean failQdrant;
        boolean failRollback;
        final List<Long> buildTargets = new ArrayList<>();
        final List<String> inFlightIds = new ArrayList<>();
        final List<Long> rollbackTargets = new ArrayList<>();
        final List<List<String>> rollbackRuleIds = new ArrayList<>();
        final KnowledgeSnapshotIngest.Snapshot result = new KnowledgeSnapshotIngest.Snapshot(
                37, 2, 96, List.of("rule-file", "rule-rev"), Map.of("SHOP", 96), Map.of("POLICY_FRESH", 96),
                List.of());

        @Override
        public KnowledgeSnapshotIngest.Snapshot build(long target, KnowledgeRevisionSource.Revision inFlight) {
            buildTargets.add(target);
            inFlightIds.add(inFlight == null ? null : inFlight.id());
            if (failBuild) {
                rollback(target, result.ruleIds());
                throw new IllegalStateException("ES 索引失败（测试 seam）");
            }
            if (failQdrant) {
                rollback(target, result.ruleIds());
                throw new IllegalStateException("Qdrant 写入失败（测试 seam）");
            }
            return result;
        }

        @Override
        public void rollback(long target, List<String> ruleIds) {
            rollbackTargets.add(target);
            rollbackRuleIds.add(ruleIds);
            if (failRollback) throw new IllegalStateException("Qdrant 回滚失败（测试 seam）");
        }
    }
}

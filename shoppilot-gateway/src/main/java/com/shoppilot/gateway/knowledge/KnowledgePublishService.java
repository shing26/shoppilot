package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.ingest.KnowledgeRevisionSource;
import com.shoppilot.gateway.ingest.KnowledgeSnapshotIngest;
import com.shoppilot.gateway.identity.TenantContext;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * B14-SP / ADR 0092 v1.1：知识修订发布即生效的网关编排。
 *
 * <p>一次发布 = 一个**完整纪元快照** = 买家下一次提问即可引用新条款且旧语料仍可检索。发布动作由
 * OpsController 先翻 biz-mock 状态（DRAFT→PUBLISHED + PENDING），随后本服务在同一请求内：取分布式锁
 * → 调用 {@link KnowledgeSnapshotIngest} 重建 target 纪元完整快照（文件语料 + 全部 PUBLISHED 修订，
 * 含刚发布的这条）→ 纪元原子推进 → 回报 EFFECTIVE / FAILED。原单条修订写分支已删除（契约 §5 AC6）。
 *
 * <p>不变量（契约 §2.1 / §3.2）：所有会推纪元的路径共用 {@link #LOCK_KEY}；快照块的
 * {@code kb_epoch} 与 bump 的 target 相同；{@code bumped != target} 不标记生效；同一修订只推一次
 * 纪元；任一步失败都回滚 target 纪元的两路块并落 FAILED，不静默吞错、不单写宣布生效。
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
    private final SnapshotPort snapshot;
    private final BatchSnapshotPort batchSnapshot;

    /** 生产装配入口。类里另有测试缝构造器，两个构造器必须显式点名，否则 Spring 会去找无参构造。 */
    @Autowired
    public KnowledgePublishService(RedissonClient redisson, KbEpoch kbEpoch, PublishStateClient publishState,
                                   KnowledgeSnapshotIngest snapshot) {
        this(redisson, kbEpoch, publishState, (SnapshotPort) snapshot, (BatchSnapshotPort) snapshot);
    }

    /** 测试缝：注入受控快照端口模拟 ES / Qdrant 单路失败与回滚，不需真起向量库。 */
    KnowledgePublishService(RedissonClient redisson, KbEpoch kbEpoch, PublishStateClient publishState,
                            SnapshotPort snapshot) {
        this(redisson, kbEpoch, publishState, snapshot,
                snapshot instanceof BatchSnapshotPort batch ? batch : null);
    }

    /** AC-KB-1 测试缝：单条与批次端口可分别受控，既有四参构造器和行为保持不变。 */
    KnowledgePublishService(RedissonClient redisson, KbEpoch kbEpoch, PublishStateClient publishState,
                            SnapshotPort snapshot, BatchSnapshotPort batchSnapshot) {
        this.redisson = redisson;
        this.kbEpoch = kbEpoch;
        this.publishState = publishState;
        this.snapshot = snapshot;
        this.batchSnapshot = batchSnapshot;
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
     * 尚未进入快照写入的失败（取锁超时 / 读取修订失败 / 中断）也要把行从 PENDING 推到 FAILED。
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
     * 在锁内重算 target、重建完整快照（幂等 upsert），同一修订仍只 bump 一次（契约 §3.3 / AC4）。
     */
    public Outcome retry(String revisionId) {
        return publish(revisionId); // target 始终在锁内按 current()+1 现算，天然满足「陈旧则新纪元重写、只 bump 一次」
    }

    /**
     * AC-KB-1：整批上传发布。调用方已把批次翻为 PENDING；这里持同一把锁，
     * 将整批 PENDING 修订并入完整快照，推进一次纪元后整批回报 EFFECTIVE。
     */
    public Outcome publishUpload(String batchId) {
        requireBatchPort();
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean acquired = false;
        long target = 0L;
        try {
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("发布锁 " + LOCK_KEY + " 获取超时，拒绝在不一致状态下写索引");
            }
            PublishStateClient.UploadBatch batch = publishState.fetchUpload(batchId);
            if (!"PENDING".equals(batch.state())) {
                throw new IllegalStateException("上传批次不在 PENDING 状态：" + batch.state());
            }
            target = kbEpoch.current() + 1;
            return runUploadPublishLocked(batch, target);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reportUploadFailedQuietly(batchId, target, "发布被中断");
            throw new IllegalStateException("发布被中断", interrupted);
        } catch (PublishAlreadyReported reported) {
            throw reported;
        } catch (RuntimeException failure) {
            reportUploadFailedQuietly(batchId, target, messageOf(failure));
            throw failure instanceof IllegalStateException illegal
                    ? illegal
                    : new IllegalStateException("上传批次发布失败：" + messageOf(failure), failure);
        } finally {
            unlockIfHeld(lock, acquired);
        }
    }

    /**
     * AC-KB-1：整批回滚。调用方已把批次翻为 ROLLING_BACK，使 ingest 源跳过它；
     * 新纪元快照只含文件语料与其余 EFFECTIVE 修订，成功后整批落 ROLLED_BACK。
     */
    public Outcome rollbackUpload(String batchId) {
        requireBatchPort();
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean acquired = false;
        long target = 0L;
        try {
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("发布锁 " + LOCK_KEY + " 获取超时，拒绝在不一致状态下写索引");
            }
            PublishStateClient.UploadBatch batch = publishState.fetchUpload(batchId);
            if (!"ROLLING_BACK".equals(batch.state())) {
                throw new IllegalStateException("上传批次不在 ROLLING_BACK 状态：" + batch.state());
            }
            target = kbEpoch.current() + 1;
            return runUploadRollbackLocked(batch, target);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            reportUploadRollbackFailedQuietly(batchId, target, "回滚被中断");
            throw new IllegalStateException("回滚被中断", interrupted);
        } catch (PublishAlreadyReported reported) {
            throw reported;
        } catch (RuntimeException failure) {
            reportUploadRollbackFailedQuietly(batchId, target, messageOf(failure));
            throw failure instanceof IllegalStateException illegal
                    ? illegal
                    : new IllegalStateException("上传批次回滚失败：" + messageOf(failure), failure);
        } finally {
            unlockIfHeld(lock, acquired);
        }
    }

    private Outcome runLocked(PublishStateClient.Revision revision, long target) {
        String id = revision.id();
        List<String> ruleIds = new ArrayList<>();
        try {
            ensureHeld();
            // 构建过程中可能已写了部分 ES / Qdrant 块；即使 build() 抛错，catch 里也要按 target 回滚。
            // B19-SP / issue #28：在途修订此刻仍是 PENDING（markEffective 在 bump 之后），
            // 必须显式传入快照构建器，避免被 source 的 EFFECTIVE 筛选误丢。
            KnowledgeSnapshotIngest.Snapshot built = snapshot.build(target, toRevision(revision));
            ruleIds = built.ruleIds();

            ensureHeld();
            long bumped = kbEpoch.bumpTo(target);
            if (bumped != target) {
                // bumpTo 本身已校验；这是契约 §5 AC3 的显式二次防线，绝不带着不一致的纪元宣布生效。
                throw new IllegalStateException("纪元推进结果 " + bumped + " 与目标 " + target + " 不一致");
            }
            publishState.markEffective(id, target, bumped);
            log.info("知识修订 {} 生效：target={} kbEpoch={} 快照块={}（文档={} 修订={}）",
                    id, target, bumped, built.chunks(), built.docs(), built.revisions());
            return new Outcome(true, id, target, bumped, ruleIds, null);
        } catch (RuntimeException failure) {
            String error = messageOf(failure);
            String rollbackError = null;
            try {
                snapshot.rollback(target, ruleIds);
            } catch (RuntimeException rollbackFailure) {
                rollbackError = "; rollback_pending=" + messageOf(rollbackFailure);
                log.error("修订 {} 的快照回滚失败，标记 rollback_pending", id, rollbackFailure);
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

    private Outcome runUploadPublishLocked(PublishStateClient.UploadBatch batch, long target) {
        String batchId = batch.batchId();
        List<String> ruleIds = new ArrayList<>();
        List<KnowledgeRevisionSource.Revision> inFlight = batch.entries().stream()
                .map(KnowledgePublishService::toRevision)
                .toList();
        if (inFlight.isEmpty()) {
            throw new IllegalStateException("上传批次没有可发布的条目：" + batchId);
        }
        try {
            ensureHeld();
            KnowledgeSnapshotIngest.Snapshot built = batchSnapshot.build(target, inFlight);
            ruleIds = built.ruleIds();

            ensureHeld();
            long bumped = kbEpoch.bumpTo(target);
            if (bumped != target) {
                throw new IllegalStateException("纪元推进结果 " + bumped + " 与目标 " + target + " 不一致");
            }
            publishState.markUploadEffective(batchId, target, bumped);
            log.info("上传批次 {} 生效：target={} kbEpoch={} 快照块={}（文档={} 修订={}）",
                    batchId, target, bumped, built.chunks(), built.docs(), built.revisions());
            return new Outcome(true, batchId, target, bumped, ruleIds, null);
        } catch (RuntimeException failure) {
            String error = messageOf(failure);
            String rollbackError = null;
            try {
                batchSnapshot.rollback(target, ruleIds);
            } catch (RuntimeException rollbackFailure) {
                rollbackError = "; rollback_pending=" + messageOf(rollbackFailure);
                log.error("上传批次 {} 的快照回滚失败，标记 rollback_pending", batchId, rollbackFailure);
            }
            String reportedError = rollbackError == null ? error : error + rollbackError;
            try {
                publishState.markUploadFailed(batchId, target, kbEpoch.current(), reportedError);
            } catch (RuntimeException auditFailure) {
                log.error("上传批次 {} 回报 FAILED 也失败（审计不可静默丢失）", batchId, auditFailure);
                throw new PublishAlreadyReported("上传批次发布失败且回报失败也失败：" + error + " / "
                        + messageOf(auditFailure), failure);
            }
            log.warn("上传批次 {} 发布失败（已回滚、纪元不变）：{}", batchId, error);
            throw new PublishAlreadyReported("上传批次发布失败：" + error, failure);
        }
    }

    private Outcome runUploadRollbackLocked(PublishStateClient.UploadBatch batch, long target) {
        String batchId = batch.batchId();
        List<String> ruleIds = new ArrayList<>();
        try {
            ensureHeld();
            KnowledgeSnapshotIngest.Snapshot built = batchSnapshot.build(target, List.of());
            ruleIds = built.ruleIds();

            ensureHeld();
            long bumped = kbEpoch.bumpTo(target);
            if (bumped != target) {
                throw new IllegalStateException("纪元推进结果 " + bumped + " 与目标 " + target + " 不一致");
            }
            publishState.markUploadRolledBack(batchId, target, bumped);
            log.info("上传批次 {} 已回滚：target={} kbEpoch={} 快照块={}（文档={} 修订={}）",
                    batchId, target, bumped, built.chunks(), built.docs(), built.revisions());
            return new Outcome(true, batchId, target, bumped, ruleIds, null);
        } catch (RuntimeException failure) {
            String error = messageOf(failure);
            String rollbackError = null;
            try {
                batchSnapshot.rollback(target, ruleIds);
            } catch (RuntimeException rollbackFailure) {
                rollbackError = "; rollback_pending=" + messageOf(rollbackFailure);
                log.error("上传批次 {} 回滚失败后的快照清理失败", batchId, rollbackFailure);
            }
            String reportedError = rollbackError == null ? error : error + rollbackError;
            try {
                publishState.markUploadRollbackFailed(batchId, target, kbEpoch.current(), reportedError);
            } catch (RuntimeException auditFailure) {
                log.error("上传批次 {} 恢复 EFFECTIVE 失败", batchId, auditFailure);
                throw new PublishAlreadyReported("上传批次回滚失败且恢复也失败：" + error + " / "
                        + messageOf(auditFailure), failure);
            }
            log.warn("上传批次 {} 回滚失败（已清理 target、恢复 EFFECTIVE）：{}", batchId, error);
            throw new PublishAlreadyReported("上传批次回滚失败：" + error, failure);
        }
    }

    private void reportUploadFailedQuietly(String batchId, long target, String error) {
        long current = kbEpoch.current();
        long reportedTarget = target > 0 ? target : current + 1;
        try {
            publishState.markUploadFailed(batchId, reportedTarget, current, error);
        } catch (RuntimeException reportingFailure) {
            log.error("上传批次 {} 的 FAILED 回报失败（行可能停在 PENDING，需人工核查）", batchId, reportingFailure);
        }
    }

    private void reportUploadRollbackFailedQuietly(String batchId, long target, String error) {
        long current = kbEpoch.current();
        long reportedTarget = target > 0 ? target : current + 1;
        try {
            publishState.markUploadRollbackFailed(batchId, reportedTarget, current, error);
        } catch (RuntimeException reportingFailure) {
            log.error("上传批次 {} 回滚失败后的 EFFECTIVE 恢复失败（可能停在 ROLLING_BACK）",
                    batchId, reportingFailure);
        }
    }

    private static KnowledgeRevisionSource.Revision toRevision(PublishStateClient.Revision revision) {
        // feedbackId 不参与切块字段集（KnowledgeSnapshotIngest 只用 id/title/body/intent/domain/scope/tenantId）。
        return new KnowledgeRevisionSource.Revision(revision.id(), revision.tenantId(), "", revision.title(),
                revision.body(), revision.intent(), revision.domain(), revision.scope(), revision.publishState());
    }

    private static KnowledgeRevisionSource.Revision toRevision(PublishStateClient.UploadEntry entry) {
        return new KnowledgeRevisionSource.Revision(entry.id(), TenantContext.current().tenantId(), "",
                entry.title(), entry.body(), entry.intent(), entry.domain(), entry.scope(),
                entry.publishState());
    }

    private void requireBatchPort() {
        if (batchSnapshot == null) {
            throw new IllegalStateException("当前发布服务未装配批量快照端口");
        }
    }

    private static void unlockIfHeld(RLock lock, boolean acquired) {
        if (acquired && lock.isHeldByCurrentThread()) {
            lock.unlock();
        }
    }

    private void ensureHeld() {
        // 租约过期后继续写会让「写块 ⇒ 纪元 == target」失效：每步前都核对仍持锁。
        RLock lock = redisson.getLock(LOCK_KEY);
        if (!lock.isHeldByCurrentThread()) {
            throw new IllegalStateException("发布锁租约已失，拒绝继续写索引");
        }
    }

    /** 发布结果，供 OpsController 计数与审计面板读取。 */
    public record Outcome(boolean effective, String revisionId, long targetEpoch, long kbEpoch,
                          List<String> ruleIds, String error) {
    }

    /** 完整快照端口：生产由 {@link KnowledgeSnapshotIngest} 实现，测试用假实现模拟单路失败/回滚。 */
    public interface SnapshotPort {
        /** 发布编排传入锁内已取到的在途修订（PENDING）；全量 ingest 不经此端口传 null。 */
        KnowledgeSnapshotIngest.Snapshot build(long target, KnowledgeRevisionSource.Revision inFlight);

        void rollback(long target, List<String> ruleIds);
    }

    /** AC-KB-1：整批发布把多条 PENDING 修订并入同一快照；回滚则传空集合重建其余有效内容。 */
    public interface BatchSnapshotPort {
        KnowledgeSnapshotIngest.Snapshot build(long target, List<KnowledgeRevisionSource.Revision> inFlight,
                                               Object... ignored);

        void rollback(long target, List<String> ruleIds);
    }
}

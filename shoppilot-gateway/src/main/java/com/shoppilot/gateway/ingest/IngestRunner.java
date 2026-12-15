package com.shoppilot.gateway.ingest;

import com.shoppilot.gateway.knowledge.KbEpoch;
import com.shoppilot.gateway.knowledge.KnowledgePublishService;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.annotation.Order;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 离线入库：一条命令把政策 Markdown 切分、向量化并写入 Qdrant 与 ES（ticket 04）。
 *
 * <p>纪元处理是这里唯一容易被想错的点：新语料写进 {@code current + 1}，全部成功后才推进纪元。
 * 先写后推意味着读侧在整个入库过程中一直服务旧纪元的一致快照，推纪元等于蓝绿发布切流量；
 * 反过来"入库后推进"会让刚写进去的条目立刻变成陈旧数据。
 *
 * <p>B14-SP v1.1：切分/双写已抽到 {@link KnowledgeSnapshotIngest}，发布与全量入库共用同一构建器；
 * 这里只保留外层锁、target 计算、纪元不变量与一次性作业的进程收尾。
 */
@Component
@Profile("ingest")
@Order(100)
public class IngestRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(IngestRunner.class);

    private final KbEpoch kbEpoch;
    private final KnowledgeSnapshotIngest snapshot;
    private final ConfigurableApplicationContext context;
    private final RedissonClient redisson;

    public IngestRunner(KbEpoch kbEpoch, KnowledgeSnapshotIngest snapshot,
                        ConfigurableApplicationContext context, RedissonClient redisson) {
        this.kbEpoch = kbEpoch;
        this.snapshot = snapshot;
        this.context = context;
        this.redisson = redisson;
    }

    @Override
    public void run(ApplicationArguments args) {
        long started = System.nanoTime();
        try {
            ingest();
            log.info("入库完成，耗时 {} 秒", (System.nanoTime() - started) / 1_000_000_000);
            // 一次性离线作业必须自己收尾：Redisson 的 netty 线程不是守护线程，main 返回后
            // JVM 不会退出，mvn spring-boot:run 于是永远不返回（scripts/up.ps1 卡在第 5 步）。
            // 先 close 让 Bean 走正常销毁，再 exit 保证进程一定结束。
            context.close();
            System.exit(0);
            return;
        } catch (KnowledgeSnapshotIngest.DependencyMissing missing) {
            // 依赖没起来是操作问题，给一条能照着做的提示，不甩堆栈
            log.error("入库中止：{}", missing.getMessage());
            System.exit(1);
        } catch (Exception failure) {
            log.error("入库失败：{}", failure.getMessage());
            System.exit(1);
        }
    }

    /** 包内可见是给变异对照用的测试缝（票 187）：run() 会 System.exit，用例只能断言抛错路径。 */
    void ingest() throws Exception {
        RLock lock = redisson.getLock(KnowledgePublishService.LOCK_KEY);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(30L, 180L, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("全量入库未取得 " + KnowledgePublishService.LOCK_KEY
                        + "，拒绝在纪元不一致状态下写索引");
            }
            ingestLocked();
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /** 锁内实际入库逻辑：构建完整快照成功后推纪元；与单条发布共用同一把锁。 */
    private void ingestLocked() throws Exception {
        long current = kbEpoch.current();
        long target = current + 1;
        KnowledgeSnapshotIngest.Snapshot built = snapshot.build(target, null);

        long bumped = kbEpoch.bumpTo(target);
        if (bumped != target) {
            throw new IllegalStateException("纪元推进结果 " + bumped + " 与目标 " + target + " 不一致");
        }
        log.info("统计 文档={} 修订={} 跳过未生效修订={} {} 规则块={} scope分布={} 意图分布={} 旧纪元={} 新纪元={}",
                built.docs(), built.revisions(), built.skippedRevisions().size(), built.skippedRevisions(),
                built.chunks(), built.scopeCounts(), built.intentCounts(), current, bumped);
    }
}

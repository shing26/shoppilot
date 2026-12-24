package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.KnowledgeRevision;
import com.shoppilot.bizmock.repo.FeedbackRepository;
import com.shoppilot.bizmock.repo.KnowledgeRevisionRepository;
import com.shoppilot.bizmock.repo.KnowledgeRevisionRepository.PublishedRevisionRow;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * 知识修订的生命周期（round43 票 185 / ADR 0078；B14-SP / ADR 0092 加发布子状态）。
 *
 * <p>两道人工门都在这里：附稿前置「反馈必须已复核完成」（ADR 0039「人工复核后才进知识库修订」
 * 的机器落点），发布/驳回是第二道显式动作。服务只做格式与状态守护，**不生成、不润色正文**。
 *
 * <p>B14-SP（ADR 0092 v1.1）把发布拆成两段：本服务把状态置 PUBLISHED + PENDING 后返回；网关发布
 * 编排服务持 `shoppilot:kb:publish:lock` 重建新纪元完整快照（文件语料 + 全部 PUBLISHED 修订，
 * 含刚发布的这条）并推进纪元，再经 {@link #markEffective}/{@link #markFailed} 回报终态。
 * 两道人工门、DRAFT→PUBLISHED|REJECTED 单向、归属检查一字不动。
 */
@Service
public class KnowledgeRevisionService {

    /** 政策意图白名单：动作意图的答案依赖具体买家数据，不存在"沉淀一条政策"可言。 */
    private static final Set<String> POLICY_INTENTS = Set.of(
            "POLICY_RETURN", "POLICY_SHIPPING", "POLICY_PROMO", "POLICY_FRESH", "POLICY_HOTEL");

    private static final Set<String> SCOPES = Set.of("SHOP", "PLATFORM");

    /** B14-SP：发布子状态常量，与 status 正交。 */
    public static final String PUBLISH_PENDING = "PENDING";
    public static final String PUBLISH_EFFECTIVE = "EFFECTIVE";
    public static final String PUBLISH_FAILED = "FAILED";

    /** B14-SP：重复发布 / 进行中的错误码（409 的 detail，供网关与前端区分）。 */
    public static final String ERROR_EFFECTIVE = "revision.effective";
    public static final String ERROR_IN_PROGRESS = "revision.publish.in_progress";
    public static final String ERROR_UPLOAD_BATCH_ROW = "upload.batch_row";
    private static final String UPLOAD_PREFIX = "kbup:";

    private static final AtomicLong REVISION_SEQ = new AtomicLong();

    private final KnowledgeRevisionRepository revisionRepository;
    private final FeedbackRepository feedbackRepository;
    private final AuditService auditService;

    public KnowledgeRevisionService(KnowledgeRevisionRepository revisionRepository,
                                    FeedbackRepository feedbackRepository, AuditService auditService) {
        this.revisionRepository = revisionRepository;
        this.feedbackRepository = feedbackRepository;
        this.auditService = auditService;
    }

    /**
     * 附稿：人工撰写的一版条款修订，挂在已复核完成的反馈下。
     *
     * <p>跨租户的 feedback 在判别器多租户下根本查不到 → 与全仓一致的 404 语义（不确认存在）。
     * 状态前置不满足回 409：请求本身没错，是这行反馈还没走到能附稿的位置。
     */
    @Transactional
    public RevisionView submit(String feedbackId, Actor author, String title, String body,
                               String intent, String domain, String scope) {
        var feedback = feedbackRepository.findById(feedbackId)
                .orElseThrow(() -> new IllegalArgumentException("feedback not found: " + feedbackId));
        // 显式归属检查：findById 不自动拼租户（ARCHITECTURE.md 已知边界），新查询必须过归属。
        if (!feedback.getTenantId().equals(TenantContextHolder.tenantId())) {
            throw new IllegalArgumentException("feedback not found: " + feedbackId);
        }
        if (!"REVIEWED".equals(feedback.getReviewStatus())) {
            throw new IllegalStateException("feedback " + feedbackId + " 尚未复核完成，不能附修订稿（ADR 0039）");
        }
        Instant now = Instant.now();
        String id = "KR" + now.toEpochMilli() + "-" + Long.toUnsignedString(REVISION_SEQ.getAndIncrement(), 36);
        KnowledgeRevision revision = new KnowledgeRevision(id, TenantContextHolder.tenantId(), feedbackId,
                title, body, intent, domain, scope, "DRAFT",
                author.name(), author.authenticated(), now);
        KnowledgeRevision saved = revisionRepository.save(revision);
        auditService.publish(AuditActions.KNOWLEDGE_REVISION_FILED, "KNOWLEDGE_REVISION", id, author,
                "复核完成的反馈附修订稿；修订进入语料还差一道发布门与一次 ingest");
        return toView(saved);
    }

    /**
     * 发布受理：DRAFT → PUBLISHED + PENDING。
     *
     * <p>EFFECTIVE / PENDING 再发布属于重复提交，回 409 且不产生第二次 bump
     * （错误码见 {@link #ERROR_EFFECTIVE}/{@link #ERROR_IN_PROGRESS}）；REJECTED 仍是终态；
     * FAILED 原稿只走 {@link #retry}。真正的完整快照重建 + bump 在网关侧完成（ADR 0092 v1.1）。
     */
    @Transactional
    public RevisionView publish(String id, Actor reviewer) {
        KnowledgeRevision revision = ownedRevision(id);
        rejectUploadBatchRow(revision, "发布");
        String state = revision.getPublishState();
        if (PUBLISH_EFFECTIVE.equals(state)) {
            throw new IllegalStateException(ERROR_EFFECTIVE);
        }
        if (PUBLISH_PENDING.equals(state)) {
            throw new IllegalStateException(ERROR_IN_PROGRESS);
        }
        // DRAFT→PUBLISHED 单向不变：REJECTED 是终态；FAILED（status 已是 PUBLISHED）只走 retry。
        if (!"DRAFT".equals(revision.getStatus())) {
            throw new IllegalStateException("knowledge revision " + id + " 不在 DRAFT 状态，不能发布");
        }
        return acceptPublish(revision, reviewer);
    }

    /**
     * 失败重试：只有 FAILED 允许；复用原 id 与已记录的 publishTargetEpoch（是否陈旧由网关判定）。
     */
    @Transactional
    public RevisionView retry(String id, Actor reviewer) {
        KnowledgeRevision revision = ownedRevision(id);
        rejectUploadBatchRow(revision, "重试");
        if (!"PUBLISHED".equals(revision.getStatus()) || !PUBLISH_FAILED.equals(revision.getPublishState())) {
            throw new IllegalStateException("只有 FAILED 的修订可以重试：" + id);
        }
        return acceptPublish(revision, reviewer);
    }

    private RevisionView acceptPublish(KnowledgeRevision revision, Actor reviewer) {
        revision.setStatus("PUBLISHED");
        revision.setPublishState(PUBLISH_PENDING);
        revision.setPublishedAt(Instant.now());
        revision.setPublishError(null);
        KnowledgeRevision saved = revisionRepository.save(revision);
        auditService.publish(AuditActions.KNOWLEDGE_REVISION_PUBLISHED, "KNOWLEDGE_REVISION", revision.getId(),
                reviewer, "修订发布受理；网关持锁双写并推进纪元后生效");
        return toView(saved);
    }

    /** 驳回：DRAFT → REJECTED，单向。驳回是终态，改稿 = 另附一稿。 */
    @Transactional
    public RevisionView reject(String id, Actor reviewer) {
        RevisionView view = transition(id, revision -> {
            rejectUploadBatchRow(revision, "驳回");
            revision.setStatus("REJECTED");
            revision.setRejectedAt(Instant.now());
            return revision;
        }, "驳回");
        auditService.publish(AuditActions.KNOWLEDGE_REVISION_REJECTED, "KNOWLEDGE_REVISION", id, reviewer,
                "修订驳回；驳回是终态，改稿请另附一稿");
        return view;
    }

    /**
     * 网关编排回报「生效」：PENDING（或重试时的 FAILED）→ EFFECTIVE，写一条 EFFECTIVE 审计。
     *
     * <p>detail 带 targetEpoch / kbEpoch / result，objectId = revision id（契约 §3.3 / AC5）。
     * 审计写失败不在这里吞——AuditService 的通道不可用直写兜底语义照旧。
     */
    @Transactional
    public RevisionView markEffective(String id, long targetEpoch, long kbEpoch, Actor reviewer) {
        KnowledgeRevision revision = ownedRevision(id);
        if (!"PUBLISHED".equals(revision.getStatus())) {
            throw new IllegalStateException("修订不在 PUBLISHED 状态，不能标记生效：" + id);
        }
        revision.setPublishState(PUBLISH_EFFECTIVE);
        revision.setPublishTargetEpoch(targetEpoch);
        revision.setPublishError(null);
        KnowledgeRevision saved = revisionRepository.save(revision);
        auditService.publish(AuditActions.KNOWLEDGE_REVISION_EFFECTIVE, "KNOWLEDGE_REVISION", id, reviewer,
                "targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch + "; result=EFFECTIVE");
        return toView(saved);
    }

    /** 网关编排回报「失败」：→ FAILED，写一条 PUBLISH_FAILED 审计，不推进纪元。 */
    @Transactional
    public RevisionView markFailed(String id, long targetEpoch, long kbEpoch, String error, Actor reviewer) {
        KnowledgeRevision revision = ownedRevision(id);
        if (!"PUBLISHED".equals(revision.getStatus())) {
            throw new IllegalStateException("修订不在 PUBLISHED 状态，不能标记失败：" + id);
        }
        revision.setPublishState(PUBLISH_FAILED);
        revision.setPublishTargetEpoch(targetEpoch);
        revision.setPublishError(truncate(error));
        KnowledgeRevision saved = revisionRepository.save(revision);
        // detail 列是 VARCHAR(255)：ES 的失败原文常有几百字符，整条 detail（含前缀）必须收进 255，
        // 否则审计落表失败、FAILED 事件静默丢失（2026-12-13 现场实测 SQLState 22001）。
        auditService.publish(AuditActions.KNOWLEDGE_REVISION_PUBLISH_FAILED, "KNOWLEDGE_REVISION", id, reviewer,
                truncateDetail("targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch
                        + "; result=FAILED; error=" + error));
        return toView(saved);
    }

    /** ingest 拉取口：全部租户的已发布修订（native 投影，绕过点见仓储注释）。 */
    @Transactional(readOnly = true)
    public List<RevisionView> listPublishedAcrossTenants() {
        return revisionRepository.findAllByStatusAcrossTenants("PUBLISHED").stream()
                .map(KnowledgeRevisionService::toView).toList();
    }

    /** 本店修订列表（发布面前置）：租户过滤自动生效，status 缺省 = 全部。 */
    @Transactional(readOnly = true)
    public List<RevisionView> listForCurrentTenant(String status) {
        var rows = status == null || status.isBlank()
                ? revisionRepository.findAll()
                : revisionRepository.findByStatusOrderByCreatedAtDesc(status);
        return rows.stream()
                .filter(revision -> !isUploadBatchRow(revision))
                .map(KnowledgeRevisionService::toView)
                .toList();
    }

    /** 网关编排在锁内读单条修订正文（含归属检查）；跨租户 404。 */
    @Transactional(readOnly = true)
    public RevisionView getForCurrentTenant(String id) {
        return toView(ownedRevision(id));
    }

    /** 校验附稿请求的形状。形状错误（400）与状态错误（409）/不存在（404）分开答。 */
    public static void validateDraft(String title, String body, String intent, String domain, String scope) {
        if (title == null || title.isBlank() || title.length() > 200) {
            throw new IllegalArgumentException("title 必填且不超过 200 字");
        }
        if (body == null || body.isBlank() || body.length() > 20_000) {
            throw new IllegalArgumentException("body 必填且不超过 20000 字");
        }
        // Set.of 的 contains(null) 是 NPE 不是 false：缺字段的残稿必须答 400 而不是炸 500。
        if (intent == null || !POLICY_INTENTS.contains(intent)) {
            throw new IllegalArgumentException("intent 必须是政策意图之一：" + POLICY_INTENTS);
        }
        if (domain == null || domain.isBlank() || domain.length() > 16) {
            throw new IllegalArgumentException("domain 必填");
        }
        if (scope == null || !SCOPES.contains(scope)) {
            throw new IllegalArgumentException("scope 只收 SHOP | PLATFORM");
        }
    }

    private RevisionView transition(String id, UnaryOperator<KnowledgeRevision> change, String action) {
        KnowledgeRevision revision = ownedRevision(id);
        if (!"DRAFT".equals(revision.getStatus())) {
            throw new IllegalStateException("knowledge revision " + id + " 不在 DRAFT 状态，不能" + action);
        }
        return toView(revisionRepository.save(change.apply(revision)));
    }

    /**
     * 显式归属检查（ADR 0005：任何查询都必须过归属；{@code findById} 不自动拼租户是
     * ARCHITECTURE.md 登记过的已知边界，新代码不许踩）。跨租户与不存在同答 404，不确认存在。
     */
    private KnowledgeRevision ownedRevision(String id) {
        KnowledgeRevision revision = revisionRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("knowledge revision not found: " + id));
        if (!revision.getTenantId().equals(TenantContextHolder.tenantId())) {
            throw new IllegalArgumentException("knowledge revision not found: " + id);
        }
        return revision;
    }

    private static boolean isUploadBatchRow(KnowledgeRevision revision) {
        return revision.getFeedbackId() != null && revision.getFeedbackId().startsWith(UPLOAD_PREFIX);
    }

    private static void rejectUploadBatchRow(KnowledgeRevision revision, String action) {
        if (isUploadBatchRow(revision)) {
            throw new IllegalStateException(ERROR_UPLOAD_BATCH_ROW);
        }
    }

    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 500 ? error : error.substring(0, 500);
    }

    /** 审计 detail 的上限是表结构给的（VARCHAR(255)），与 publish_error 的 500 不是同一个口径。 */
    private static String truncateDetail(String detail) {
        return detail.length() <= 255 ? detail : detail.substring(0, 252) + "...";
    }

    private static RevisionView toView(KnowledgeRevision revision) {
        return new RevisionView(revision.getId(), revision.getTenantId(), revision.getFeedbackId(),
                revision.getTitle(), revision.getBody(), revision.getIntent(), revision.getDomain(),
                revision.getScope(), revision.getStatus(), revision.getCreatedAt(),
                revision.getPublishedAt(), revision.getRejectedAt(),
                revision.getPublishState(), revision.getPublishTargetEpoch(), revision.getPublishError());
    }

    private static RevisionView toView(PublishedRevisionRow row) {
        return new RevisionView(row.getId(), row.getTenantId(), row.getFeedbackId(), row.getTitle(),
                row.getBody(), row.getIntent(), row.getDomain(), row.getScope(), "PUBLISHED",
                row.getCreatedAt().toInstant(), null, null,
                row.getPublishState(), row.getPublishTargetEpoch(), null);
    }

    public record RevisionView(String id, String tenantId, String feedbackId, String title, String body,
                               String intent, String domain, String scope, String status, Instant createdAt,
                               Instant publishedAt, Instant rejectedAt, String publishState,
                               Long publishTargetEpoch, String publishError) {
    }
}

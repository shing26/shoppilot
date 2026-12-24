package com.shoppilot.bizmock.service;

import com.shoppilot.bizmock.audit.AuditService;
import com.shoppilot.bizmock.domain.KnowledgeRevision;
import com.shoppilot.bizmock.repo.KnowledgeRevisionRepository;
import com.shoppilot.bizmock.tenant.TenantContextHolder;
import com.shoppilot.tool.audit.Actor;
import com.shoppilot.tool.audit.AuditActions;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * AC-KB-1：Markdown/CSV FAQ 批次的生命周期。
 *
 * <p>一个批次复用 {@code knowledge_revisions} 的多行，共享 {@code feedback_id=kbup:<batchId>}。
 * 批次动作整批在同一事务里迁移，避免只发布或只回滚半个批次；所有读写都由
 * {@code @TenantId} 判别器加租户谓词，并再做一次显式归属检查。
 */
@Service
public class KnowledgeUploadService {

    public static final String FEEDBACK_PREFIX = "kbup:";
    public static final String ERROR_NOT_FOUND = "upload.not_found";
    public static final String ERROR_PUBLISH_IN_PROGRESS = "upload.publish.in_progress";
    public static final String ERROR_EFFECTIVE = "upload.effective";
    public static final String ERROR_ROLLED_BACK = "upload.rolled_back";
    public static final String ERROR_NOT_EFFECTIVE = "upload.not_effective";

    private static final Set<String> POLICY_INTENTS = Set.of(
            "POLICY_RETURN", "POLICY_SHIPPING", "POLICY_PROMO", "POLICY_FRESH", "POLICY_HOTEL");
    private static final Set<String> DOMAINS = Set.of("ECOMMERCE", "HOTEL");
    private static final int MAX_ENTRIES = 200;

    private final KnowledgeRevisionRepository revisionRepository;
    private final AuditService auditService;

    public KnowledgeUploadService(KnowledgeRevisionRepository revisionRepository, AuditService auditService) {
        this.revisionRepository = revisionRepository;
        this.auditService = auditService;
    }

    @Transactional
    public BatchView create(String sourceName, String format, List<EntryInput> entries, Actor actor) {
        validateCreate(sourceName, format, entries);
        String normalizedFormat = format.strip().toUpperCase();
        String batchId = newBatchId(sourceName, normalizedFormat);
        String feedbackId = FEEDBACK_PREFIX + batchId;
        String tenantId = TenantContextHolder.tenantId();
        Instant now = Instant.now();
        List<KnowledgeRevision> rows = new ArrayList<>(entries.size());
        for (EntryInput entry : entries) {
            rows.add(new KnowledgeRevision(newRevisionId(), tenantId, feedbackId,
                    entry.title().strip(), entry.body().strip(), entry.intent().strip(),
                    entry.domain().strip(), "SHOP", "DRAFT",
                    actor.name(), actor.authenticated(), now));
        }
        revisionRepository.saveAll(rows);
        auditService.publish(AuditActions.KNOWLEDGE_UPLOAD_CREATED, "KNOWLEDGE_UPLOAD", batchId, actor,
                "format=" + normalizedFormat + "; entries=" + rows.size() + "; scope=SHOP");
        return view(rows);
    }

    @Transactional(readOnly = true)
    public List<BatchSummary> list() {
        List<KnowledgeRevision> rows = revisionRepository
                .findByFeedbackIdStartingWithOrderByCreatedAtAsc(FEEDBACK_PREFIX);
        Map<String, List<KnowledgeRevision>> grouped = new LinkedHashMap<>();
        for (KnowledgeRevision row : rows) {
            if (!isUploadRow(row)) {
                continue;
            }
            grouped.computeIfAbsent(row.getFeedbackId(), ignored -> new ArrayList<>()).add(row);
        }
        List<BatchSummary> summaries = new ArrayList<>();
        for (List<KnowledgeRevision> batchRows : grouped.values()) {
            BatchView view = view(batchRows);
            summaries.add(new BatchSummary(view.batchId(), view.sourceName(), view.format(), view.state(),
                    view.publishState(), view.publishTargetEpoch(), view.publishError(), view.entryCount(),
                    view.createdAt()));
        }
        summaries.sort(Comparator.comparing(BatchSummary::createdAt).reversed()
                .thenComparing(BatchSummary::batchId));
        return List.copyOf(summaries);
    }

    @Transactional(readOnly = true)
    public BatchView get(String batchId) {
        return view(ownedRows(batchId));
    }

    @Transactional
    public BatchView acceptPublish(String batchId, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        String state = stateOf(rows);
        switch (state) {
            case "DRAFT", "FAILED" -> {
                Instant now = Instant.now();
                forEach(rows, row -> {
                    row.setStatus("PUBLISHED");
                    row.setPublishState("PENDING");
                    row.setPublishedAt(now);
                    row.setPublishError(null);
                });
                revisionRepository.saveAll(rows);
                return view(rows);
            }
            case "PENDING" -> throw conflict(ERROR_PUBLISH_IN_PROGRESS, "上传批次正在发布");
            case "EFFECTIVE" -> throw conflict(ERROR_EFFECTIVE, "上传批次已经生效");
            case "ROLLED_BACK" -> throw conflict(ERROR_ROLLED_BACK, "上传批次已经回滚");
            default -> throw conflict(ERROR_PUBLISH_IN_PROGRESS, "上传批次当前不可发布：" + state);
        }
    }

    @Transactional
    public BatchView markEffective(String batchId, long targetEpoch, long kbEpoch, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        requireState(rows, "PENDING", "上传批次不在待生效状态");
        forEach(rows, row -> {
            row.setPublishState("EFFECTIVE");
            row.setPublishTargetEpoch(targetEpoch);
            row.setPublishError(null);
        });
        revisionRepository.saveAll(rows);
        auditService.publish(AuditActions.KNOWLEDGE_UPLOAD_EFFECTIVE, "KNOWLEDGE_UPLOAD", batchId, actor,
                auditDetail("targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch + "; result=EFFECTIVE"));
        return view(rows);
    }

    @Transactional
    public BatchView markFailed(String batchId, long targetEpoch, long kbEpoch, String error, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        requireState(rows, "PENDING", "上传批次不在待生效状态");
        String storedError = truncate(error);
        forEach(rows, row -> {
            row.setPublishState("FAILED");
            row.setPublishTargetEpoch(targetEpoch);
            row.setPublishError(storedError);
        });
        revisionRepository.saveAll(rows);
        auditService.publish(AuditActions.KNOWLEDGE_UPLOAD_PUBLISH_FAILED, "KNOWLEDGE_UPLOAD", batchId, actor,
                auditDetail("targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch
                        + "; result=FAILED; error=" + error));
        return view(rows);
    }

    @Transactional
    public BatchView acceptRollback(String batchId, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        requireState(rows, "EFFECTIVE", "只有已生效的上传批次可以回滚");
        forEach(rows, row -> row.setPublishState("ROLLING_BACK"));
        revisionRepository.saveAll(rows);
        return view(rows);
    }

    @Transactional
    public BatchView markRolledBack(String batchId, long targetEpoch, long kbEpoch, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        requireState(rows, "ROLLING_BACK", "上传批次不在回滚中状态");
        Instant now = Instant.now();
        forEach(rows, row -> {
            row.setStatus("REJECTED");
            row.setPublishState("ROLLED_BACK");
            row.setRejectedAt(now);
            row.setPublishTargetEpoch(targetEpoch);
            row.setPublishError(null);
        });
        revisionRepository.saveAll(rows);
        auditService.publish(AuditActions.KNOWLEDGE_UPLOAD_ROLLED_BACK, "KNOWLEDGE_UPLOAD", batchId, actor,
                auditDetail("targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch + "; result=ROLLED_BACK"));
        return view(rows);
    }

    @Transactional
    public BatchView markRollbackFailed(String batchId, long targetEpoch, long kbEpoch, String error, Actor actor) {
        List<KnowledgeRevision> rows = ownedRows(batchId);
        requireState(rows, "ROLLING_BACK", "上传批次不在回滚中状态");
        String storedError = truncate(error);
        forEach(rows, row -> {
            row.setPublishState("EFFECTIVE");
            row.setPublishError(storedError);
        });
        revisionRepository.saveAll(rows);
        auditService.publish(AuditActions.KNOWLEDGE_UPLOAD_ROLLBACK_FAILED, "KNOWLEDGE_UPLOAD", batchId, actor,
                auditDetail("targetEpoch=" + targetEpoch + "; kbEpoch=" + kbEpoch
                        + "; result=EFFECTIVE; error=" + error));
        return view(rows);
    }

    private List<KnowledgeRevision> ownedRows(String batchId) {
        if (batchId == null || batchId.isBlank() || !validBatchId(batchId)) {
            throw notFound();
        }
        List<KnowledgeRevision> rows = revisionRepository
                .findByFeedbackIdOrderByCreatedAtAsc(FEEDBACK_PREFIX + batchId);
        String tenantId = TenantContextHolder.tenantId();
        if (rows.isEmpty() || rows.stream().anyMatch(row -> !tenantId.equals(row.getTenantId()))) {
            throw notFound();
        }
        return rows;
    }

    private static void validateCreate(String sourceName, String format, List<EntryInput> entries) {
        if (sourceName == null || sourceName.isBlank()) {
            throw invalid("sourceName 必填");
        }
        if (!"MD".equalsIgnoreCase(format) && !"CSV".equalsIgnoreCase(format)) {
            throw invalid("format 只收 MD | CSV");
        }
        if (entries == null || entries.isEmpty() || entries.size() > MAX_ENTRIES) {
            throw invalid("entries 必须为 1-" + MAX_ENTRIES + " 条");
        }
        for (EntryInput entry : entries) {
            if (entry == null) {
                throw invalid("entry 不能为空");
            }
            if (entry.title() == null || entry.title().isBlank() || entry.title().strip().length() > 200) {
                throw invalid("title 必填且不超过 200 字");
            }
            if (entry.body() == null || entry.body().isBlank() || entry.body().strip().length() > 20_000) {
                throw invalid("body 必填且不超过 20000 字");
            }
            if (entry.intent() == null || !POLICY_INTENTS.contains(entry.intent().strip())) {
                throw invalid("intent 不是政策意图");
            }
            if (entry.domain() == null || !DOMAINS.contains(entry.domain().strip())) {
                throw invalid("domain 只收 ECOMMERCE | HOTEL");
            }
        }
    }

    private static BatchView view(List<KnowledgeRevision> rows) {
        List<KnowledgeRevision> ordered = rows.stream()
                .sorted(Comparator.comparing(KnowledgeRevision::getCreatedAt)
                        .thenComparing(KnowledgeRevision::getId))
                .toList();
        KnowledgeRevision first = ordered.get(0);
        String batchId = batchIdOf(first);
        String format = formatOf(batchId);
        String sourceName = sourceNameOf(batchId);
        String state = stateOf(ordered);
        Long target = consistentTarget(ordered);
        String error = first.getPublishError();
        List<BatchEntryView> entries = ordered.stream().map(row -> new BatchEntryView(
                row.getId(), row.getTitle(), row.getBody(), row.getIntent(), row.getDomain(),
                row.getScope(), row.getStatus(), row.getPublishState(), row.getPublishTargetEpoch())).toList();
        return new BatchView(batchId, sourceName, format, state, first.getPublishState(), target, error,
                ordered.size(), first.getCreatedAt(), entries);
    }

    private static String stateOf(List<KnowledgeRevision> rows) {
        if (rows.isEmpty()) {
            throw new IllegalStateException("上传批次没有行");
        }
        String status = rows.get(0).getStatus();
        String publishState = rows.get(0).getPublishState();
        for (KnowledgeRevision row : rows) {
            if (!status.equals(row.getStatus()) || !java.util.Objects.equals(publishState, row.getPublishState())) {
                throw new IllegalStateException("上传批次状态不一致");
            }
        }
        if ("DRAFT".equals(status)) {
            return "DRAFT";
        }
        if ("PUBLISHED".equals(status)) {
            if ("PENDING".equals(publishState)) {
                return "PENDING";
            }
            if ("EFFECTIVE".equals(publishState)) {
                return "EFFECTIVE";
            }
            if ("FAILED".equals(publishState)) {
                return "FAILED";
            }
            if ("ROLLING_BACK".equals(publishState)) {
                return "ROLLING_BACK";
            }
        }
        if ("REJECTED".equals(status) && "ROLLED_BACK".equals(publishState)) {
            return "ROLLED_BACK";
        }
        throw new IllegalStateException("上传批次处于未知状态：" + status + "/" + publishState);
    }

    private static void requireState(List<KnowledgeRevision> rows, String expected, String message) {
        String actual = stateOf(rows);
        if (!expected.equals(actual)) {
            throw conflict(codeForState(actual), message + "：" + actual);
        }
    }

    private static String codeForState(String state) {
        return switch (state) {
            case "EFFECTIVE" -> ERROR_EFFECTIVE;
            case "ROLLED_BACK" -> ERROR_ROLLED_BACK;
            case "PENDING", "ROLLING_BACK" -> ERROR_PUBLISH_IN_PROGRESS;
            default -> ERROR_NOT_EFFECTIVE;
        };
    }

    private static Long consistentTarget(List<KnowledgeRevision> rows) {
        Long target = rows.get(0).getPublishTargetEpoch();
        for (KnowledgeRevision row : rows) {
            if (!java.util.Objects.equals(target, row.getPublishTargetEpoch())) {
                throw new IllegalStateException("上传批次目标纪元不一致");
            }
        }
        return target;
    }

    private static void forEach(List<KnowledgeRevision> rows, Consumer<KnowledgeRevision> change) {
        rows.forEach(change);
    }

    private static boolean isUploadRow(KnowledgeRevision row) {
        return row.getFeedbackId() != null
                && row.getFeedbackId().startsWith(FEEDBACK_PREFIX)
                && row.getFeedbackId().length() > FEEDBACK_PREFIX.length();
    }

    private static boolean validBatchId(String batchId) {
        return batchId.length() <= 35 && !batchId.contains("/") && !batchId.contains("\\");
    }

    private static String batchIdOf(KnowledgeRevision row) {
        return row.getFeedbackId().substring(FEEDBACK_PREFIX.length());
    }

    private static String formatOf(String batchId) {
        return batchId.endsWith(".csv") ? "CSV" : "MD";
    }

    private static String sourceNameOf(String batchId) {
        int dash = batchId.indexOf('-');
        return dash < 0 || dash == batchId.length() - 1 ? batchId : batchId.substring(dash + 1);
    }

    private static String newBatchId(String sourceName, String format) {
        String ext = "CSV".equals(format) ? "csv" : "md";
        int maxSlug = "CSV".equals(format) ? 13 : 14;
        String slug = cleanSlug(sourceName, ext, maxSlug);
        String stamp = Long.toString(System.currentTimeMillis(), 36);
        String random = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        return "u" + stamp + random + "-" + slug + "." + ext;
    }

    private static String cleanSlug(String sourceName, String ext, int maxLength) {
        String name = sourceName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        String lower = name.toLowerCase();
        String suffix = "." + ext;
        if (lower.endsWith(suffix)) {
            name = name.substring(0, name.length() - suffix.length());
        } else if ("md".equals(ext) && lower.endsWith(".markdown")) {
            name = name.substring(0, name.length() - ".markdown".length());
        }
        String slug = name.toLowerCase()
                .replaceAll("[^a-z0-9_-]+", "-")
                .replaceAll("-+", "-")
                .replaceAll("^-+|-+$", "");
        if (slug.isEmpty()) {
            slug = "faq";
        }
        return slug.length() <= maxLength ? slug : slug.substring(0, maxLength);
    }

    private static String newRevisionId() {
        return "KU" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String truncate(String error) {
        if (error == null || error.isEmpty()) {
            return "发布编排失败";
        }
        return error.length() <= 500 ? error : error.substring(0, 500);
    }

    private static String auditDetail(String detail) {
        return detail.length() <= 255 ? detail : detail.substring(0, 252) + "...";
    }

    private static Problem invalid(String message) {
        return new Problem(400, "upload.invalid", message);
    }

    private static Problem notFound() {
        return new Problem(404, ERROR_NOT_FOUND, "上传批次不存在");
    }

    private static Problem conflict(String code, String message) {
        return new Problem(409, code, message);
    }

    public record EntryInput(String title, String body, String intent, String domain) {
    }

    public record BatchEntryView(String id, String title, String body, String intent, String domain,
                                 String scope, String status, String publishState, Long publishTargetEpoch) {
    }

    public record BatchView(String batchId, String sourceName, String format, String state,
                            String publishState, Long publishTargetEpoch, String publishError,
                            int entryCount, Instant createdAt, List<BatchEntryView> entries) {
    }

    public record BatchSummary(String batchId, String sourceName, String format, String state,
                               String publishState, Long publishTargetEpoch, String publishError,
                               int entryCount, Instant createdAt) {
    }

    /** 控制器按 status/code 原样输出内部 JSON，不把内部错误伪装成成功。 */
    public static final class Problem extends RuntimeException {
        private final int status;
        private final String code;

        public Problem(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }
}

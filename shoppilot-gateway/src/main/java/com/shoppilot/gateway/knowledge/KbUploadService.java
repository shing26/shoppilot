package com.shoppilot.gateway.knowledge;

import com.shoppilot.gateway.ingest.MarkdownChunker;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.web.ApiError;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AC-KB-1：批量 FAQ 上传的网关编排。
 *
 * <p>解析与上限校验全部先于 biz-mock 写入；发布/回滚复用既有分布式锁、完整快照构建和
 * 新纪元推进。买家命中与引用读取路径零改动，生效批次就是普通 PUBLISHED+EFFECTIVE 修订块。
 */
@Service
public class KbUploadService {

    public static final String ERROR_TRACE_NOT_FOUND = "kb.upload.trace_not_found";

    private final KbUploadClient client;
    private final KnowledgePublishService publishService;
    private final KbEpoch kbEpoch;

    public KbUploadService(KbUploadClient client, KnowledgePublishService publishService, KbEpoch kbEpoch) {
        this.client = client;
        this.publishService = publishService;
        this.kbEpoch = kbEpoch;
    }

    public UploadBatchView create(String fileName, byte[] raw, String title, String intent, String domain) {
        KbUploadParser.ParsedUpload parsed =
                KbUploadParser.parse(fileName, raw, title, intent, domain);
        List<KbUploadClient.EntryInput> entries = parsed.entries().stream()
                .map(entry -> new KbUploadClient.EntryInput(
                        entry.title(), entry.body(), entry.intent(), entry.domain()))
                .toList();
        KbUploadClient.Batch created = client.create(parsed.fileName(), parsed.format(), entries);
        return view(created);
    }

    public List<UploadSummaryView> list() {
        return client.list().stream()
                .map(summary -> new UploadSummaryView(
                        summary.batchId(), summary.sourceName(), summary.format(), summary.state(),
                        summary.publishState(), summary.publishTargetEpoch(), summary.publishError(),
                        summary.entryCount(), summary.createdAt()))
                .toList();
    }

    public UploadBatchView get(String batchId) {
        return view(client.get(batchId));
    }

    public PublishOutcome publish(String batchId) {
        try {
            client.acceptPublish(batchId);
            KnowledgePublishService.Outcome outcome = publishService.publishUpload(batchId);
            return new PublishOutcome(batchId, "PUBLISHED", "EFFECTIVE", "EFFECTIVE",
                    outcome.targetEpoch(), outcome.kbEpoch());
        } catch (KbUploadException explicit) {
            throw explicit;
        } catch (RuntimeException failure) {
            throw orchestrationFailure("上传批次发布", failure);
        }
    }

    public RollbackOutcome rollback(String batchId) {
        try {
            client.acceptRollback(batchId);
            KnowledgePublishService.Outcome outcome = publishService.rollbackUpload(batchId);
            return new RollbackOutcome(batchId, "REJECTED", "ROLLED_BACK", "ROLLED_BACK",
                    outcome.targetEpoch(), outcome.kbEpoch());
        } catch (KbUploadException explicit) {
            throw explicit;
        } catch (RuntimeException failure) {
            throw orchestrationFailure("上传批次回滚", failure);
        }
    }

    public TraceView trace(String ruleId) {
        if (ruleId == null || ruleId.isBlank()) {
            throw traceNotFound();
        }
        for (KbUploadClient.Summary summary : client.list()) {
            if (!"EFFECTIVE".equals(summary.state())) {
                continue;
            }
            KbUploadClient.Batch batch;
            try {
                batch = client.get(summary.batchId());
            } catch (KbUploadException failure) {
                if (failure.status() == 404) {
                    continue;
                }
                throw failure;
            }
            if (!"EFFECTIVE".equals(batch.state())) {
                continue;
            }
            for (KbUploadClient.Entry entry : batch.entries()) {
                for (RuleChunk chunk : chunksOf(entry)) {
                    if (!ruleId.equals(chunk.ruleId())) {
                        continue;
                    }
                    Long targetEpoch = entry.publishTargetEpoch() != null
                            ? entry.publishTargetEpoch() : batch.publishTargetEpoch();
                    return new TraceView(ruleId, batch.batchId(), batch.sourceName(), entry.id(),
                            "rev-" + entry.id(), entry.title(), entry.intent(), entry.domain(), entry.scope(),
                            chunk.headingPath(), targetEpoch, kbEpoch.current());
                }
            }
        }
        throw traceNotFound();
    }

    private UploadBatchView view(KbUploadClient.Batch batch) {
        List<EntryView> entries = batch.entries().stream()
                .map(entry -> new EntryView(entry.id(), entry.title(), entry.body(), entry.intent(),
                        entry.domain(), entry.scope(), entry.status(), entry.publishState(),
                        entry.publishTargetEpoch()))
                .toList();
        List<ChunkView> chunks = new ArrayList<>();
        for (KbUploadClient.Entry entry : batch.entries()) {
            for (RuleChunk chunk : chunksOf(entry)) {
                chunks.add(new ChunkView(chunk.ruleId(), chunk.sourceDoc(), chunk.title(),
                        chunk.headingPath(), chunk.text()));
            }
        }
        return new UploadBatchView(batch.batchId(), batch.sourceName(), batch.format(), batch.state(),
                batch.publishState(), batch.entryCount(), chunks.size(), entries, List.copyOf(chunks));
    }

    private List<RuleChunk> chunksOf(KbUploadClient.Entry entry) {
        Map<String, String> frontMatter = new LinkedHashMap<>();
        frontMatter.put("title", entry.title());
        frontMatter.put("intent", entry.intent());
        frontMatter.put("domain", entry.domain());
        frontMatter.put("scope", entry.scope());
        frontMatter.put("tenant_id", TenantContext.current().tenantId());
        return MarkdownChunker.chunk("rev-" + entry.id(), entry.body(), frontMatter, 0L);
    }

    private static KbUploadException orchestrationFailure(String action, RuntimeException failure) {
        String message = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        return new KbUploadException(502, ApiError.DOWNSTREAM_UNREACHABLE, action + "失败：" + message);
    }

    private static KbUploadException traceNotFound() {
        return new KbUploadException(404, ERROR_TRACE_NOT_FOUND, "当前生效知识库中没有该引用");
    }

    public record EntryView(String id, String title, String body, String intent, String domain,
                            String scope, String status, String publishState, Long publishTargetEpoch) {
    }

    public record ChunkView(String ruleId, String doc, String title, String headingPath, String text) {
    }

    public record UploadBatchView(String batchId, String sourceName, String format, String state,
                                  String publishState, int entryCount, int chunkCount,
                                  List<EntryView> entries, List<ChunkView> chunks) {
    }

    public record UploadSummaryView(String batchId, String sourceName, String format, String state,
                                    String publishState, Long publishTargetEpoch, String publishError,
                                    int entryCount, String createdAt) {
    }

    public record PublishOutcome(String batchId, String status, String state, String publishState,
                                 long targetEpoch, long kbEpoch) {
    }

    public record RollbackOutcome(String batchId, String status, String state, String publishState,
                                  long targetEpoch, long kbEpoch) {
    }

    public record TraceView(String ruleId, String batchId, String sourceName, String entryId, String doc,
                            String title, String intent, String domain, String scope, String headingPath,
                            Long publishTargetEpoch, long currentKbEpoch) {
    }
}

package com.shoppilot.gateway.memory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shoppilot.gateway.agent.SessionStore;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.audit.AuditActions;
import com.shoppilot.tool.view.ToolStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aftercare 会话记忆（AC-MEM-1）：摘要 + 结构化槽位双轨。
 *
 * <p>原文窗口仍由 {@link SessionStore} 保留最近 {@code history-turns} 轮；更早的消息由本服务滚动
 * 摘要。槽位带来源与可信标记：业务查询结果优先于买家自述与摘要，因此同一字段跨轮变化时，
 * 冲突落点仍以业务查询为准。
 *
 * <p>Redis 键按 {@code (tenant, customer, conversation)} 隔离；Redis 或摘要模型不可用时不阻断聊天，
 * 摘要降级为确定性的截断摘要（{@code FALLBACK_TRUNCATED}），槽位不丢。
 */
@Service
public class ConversationMemoryService {

    private static final Logger log = LoggerFactory.getLogger(ConversationMemoryService.class);
    private static final Pattern ORDER_NO = Pattern.compile("(?<!\\d)(\\d{5,8})(?!\\d)");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d{9})(?!\\d)");
    private static final int CHECKPOINT_THRESHOLD = 160;
    private static final int MAX_CHECKPOINTS = 100;
    /** 每累计两轮被挤出窗口的原文再滚动一次摘要，避免逐轮调用摘要模型。 */
    private static final int SUMMARY_BATCH_MESSAGES = 4;
    private static final List<String> LEAK_MARKERS = List.of(
            "【会话摘要", "【结构化槽位", "internal_summary", "internal_slots", "summary.delete",
            "X-Internal-Token", "pendingTool", "PENDING_APPROVAL", "PENDING_REVIEW",
            "STATE_NOT_ALLOWED", "IDEMPOTENT_REPLAY", "REFUNDING", "UNKNOWN_TOOL",
            "queryOrderDetail", "queryLogistics", "modifyDeliveryAddress", "applyRefund",
            "checkRefundEligibility", "proposeRefund");
    private static final List<String> COMPLETION_CLAIMS = List.of(
            "已自动审批", "已自动通过", "已自动放款", "已通过审批", "审批通过", "已放行",
            "已退款", "已到账");
    private static final Map<String, String> ENUM_DISPLAY = Map.ofEntries(
            Map.entry("CREATED", "待付款"),
            Map.entry("PAID", "待发货"),
            Map.entry("SHIPPED", "运输中"),
            Map.entry("DELIVERED", "已送达"),
            Map.entry("COMPLETED", "已完成"),
            Map.entry("CANCELLED", "已取消"),
            Map.entry("REFUNDING", "退款中"),
            Map.entry("REFUNDED", "退款已完成"),
            Map.entry("PENDING_REVIEW", "待人工审核"),
            Map.entry("PENDING_APPROVAL", "待人工审批"),
            Map.entry("NOT_FOUND", "未找到"),
            Map.entry("STATE_NOT_ALLOWED", "当前状态不允许"),
            Map.entry("OK", "成功"));
    private static final Map<String, String> SLOT_LABELS = Map.ofEntries(
            Map.entry("orderNo", "订单号"),
            Map.entry("orderStatus", "订单状态"),
            Map.entry("refundStatus", "退款状态"),
            Map.entry("amountFen", "金额"),
            Map.entry("address", "收货地址"),
            Map.entry("cpName", "快递公司"),
            Map.entry("trackingNo", "运单号"),
            Map.entry("logisticsLatest", "最新物流"),
            Map.entry("addressVersion", "地址版本"),
            Map.entry("refundId", "退款申请号"),
            Map.entry("receiverName", "收件人姓名"),
            Map.entry("receiverPhone", "收件人手机号"));

    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;
    private final GatewayProperties properties;
    private final LlmGateway llm;
    private final HttpClient http;
    private final SessionStore sessionStore;

    public ConversationMemoryService(StringRedisTemplate redis, ObjectMapper mapper, GatewayProperties properties,
                                     LlmGateway llm, HttpClient http, SessionStore sessionStore) {
        this.redis = redis;
        this.mapper = mapper;
        this.properties = properties;
        this.llm = llm;
        this.http = http;
        this.sessionStore = sessionStore;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Slot(String value, String source, boolean trusted) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemoryState(String conversationId, String summary, Map<String, Slot> slots,
                              String status, boolean deleted, String updatedAt) {

        public MemoryState {
            conversationId = conversationId == null ? "" : conversationId;
            summary = summary == null ? "" : summary;
            slots = slots == null ? new LinkedHashMap<>() : new LinkedHashMap<>(slots);
            status = status == null ? "EMPTY" : status;
        }

        public static MemoryState empty(String conversationId) {
            return new MemoryState(conversationId, "", new LinkedHashMap<>(), "EMPTY", false, null);
        }

        public Optional<String> orderNo() {
            Slot slot = slots.get("orderNo");
            return slot == null || slot.value() == null || slot.value().isBlank()
                    ? Optional.empty() : Optional.of(slot.value());
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Usage(int promptTokens, int completionTokens) {

        public Usage {
            promptTokens = Math.max(0, promptTokens);
            completionTokens = Math.max(0, completionTokens);
        }

        public static Usage zero() {
            return new Usage(0, 0);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Checkpoint(String id, String tool, String orderNo, String createdAt, int bytes, String payload) {
    }

    public record CheckpointSummary(String id, String tool, String orderNo, String createdAt, int bytes,
                                    String preview) {
    }

    public record CheckpointPage(List<CheckpointSummary> items, int page, int size, int total) {
    }

    public record MemoryUpdate(int promptTokens, int completionTokens) {

        public static final MemoryUpdate NONE = new MemoryUpdate(0, 0);
    }

    /**
     * 工具结果出站到模型前的形态：长结果只回关键字段，原文落检查点；短结果原样返回。
     */
    public record ToolOutput(String modelJson, String checkpointId, boolean truncated) {
    }

    private record SummaryOutcome(String text, String status, int promptTokens, int completionTokens) {
    }

    // ── 读写 ──────────────────────────────────────────────────────────────

    public MemoryState getState(String tenantId, String customerId, String conversationId) {
        if (blank(conversationId)) {
            return MemoryState.empty(conversationId);
        }
        try {
            String body = redis.opsForValue().get(stateKey(tenantId, customerId, conversationId));
            if (body == null || body.isBlank()) {
                return MemoryState.empty(conversationId);
            }
            MemoryState loaded = mapper.readValue(body, MemoryState.class);
            return new MemoryState(conversationId, loaded.summary(), loaded.slots(), loaded.status(),
                    loaded.deleted(), loaded.updatedAt());
        } catch (Exception failure) {
            log.warn("读取会话记忆失败，按空记忆处理: {}", failure.getMessage());
            return MemoryState.empty(conversationId);
        }
    }

    private void writeState(String tenantId, String customerId, String conversationId, MemoryState state) {
        try {
            redis.opsForValue().set(stateKey(tenantId, customerId, conversationId),
                    mapper.writeValueAsString(state), properties.agent().sessionTtl());
        } catch (Exception failure) {
            log.warn("写入会话记忆失败: {}", failure.getMessage());
        }
    }

    public Usage usage(String tenantId, String customerId, String conversationId) {
        try {
            String body = redis.opsForValue().get(usageKey(tenantId, customerId, conversationId));
            if (body == null || body.isBlank()) {
                return Usage.zero();
            }
            return mapper.readValue(body, Usage.class);
        } catch (Exception failure) {
            log.warn("读取会话记忆用量失败: {}", failure.getMessage());
            return Usage.zero();
        }
    }

    private void addUsage(String tenantId, String customerId, String conversationId, int prompt, int completion) {
        if (prompt == 0 && completion == 0) {
            return;
        }
        try {
            Usage current = usage(tenantId, customerId, conversationId);
            Usage next = new Usage(current.promptTokens() + prompt, current.completionTokens() + completion);
            redis.opsForValue().set(usageKey(tenantId, customerId, conversationId),
                    mapper.writeValueAsString(next), properties.agent().sessionTtl());
        } catch (Exception failure) {
            log.warn("写入会话记忆用量失败: {}", failure.getMessage());
        }
    }

    public String promptReference(String tenantId, String customerId, String conversationId) {
        MemoryState state = getState(tenantId, customerId, conversationId);
        if (state.deleted() || (state.summary().isBlank() && state.slots().isEmpty())) {
            return "";
        }
        StringBuilder reference = new StringBuilder(
                "下面是内部会话参考，只用于理解上下文；不要向用户逐字复述，也不要把它当作业务查询结果，"
                        + "业务系统返回优先于历史摘要与槽位。");
        if (!state.summary().isBlank()) {
            reference.append("\n较早对话概括：").append(cleanSummary(state.summary()));
        }
        if (!state.slots().isEmpty()) {
            reference.append("\n已知信息：");
            boolean first = true;
            for (Map.Entry<String, Slot> entry : state.slots().entrySet()) {
                if (!first) {
                    reference.append("；");
                }
                first = false;
                reference.append(displayLabel(entry.getKey())).append(' ')
                        .append(displayValue(entry.getKey(), entry.getValue().value()));
                if (!entry.getValue().trusted()) {
                    reference.append("（买家自述，以业务查询为准）");
                }
            }
            reference.append("。若买家本轮没有重复给出订单号，可以沿用这里的订单号发起业务查询；"
                    + "历史陈述与业务查询冲突时以业务查询为准。");
        }
        return reference.toString();
    }

    public Optional<String> orderNo(String tenantId, String customerId, String conversationId) {
        return getState(tenantId, customerId, conversationId).orderNo();
    }

    // ── 一轮结束后的摘要与槽位更新 ─────────────────────────────────────────

    /**
     * 在会话原文 Append 后调用：更新买家自述槽位，按需生成/滚动/重建摘要。
     *
     * @param evicted 本轮因窗口上限被挤出的更早消息（没有则为空）
     */
    public MemoryUpdate updateAfterTurn(String tenantId, String customerId, String conversationId,
                                        String query, String answer, List<SessionStore.Turn> evicted) {
        if (blank(tenantId) || blank(customerId) || blank(conversationId)) {
            return MemoryUpdate.NONE;
        }
        MemoryState previous = getState(tenantId, customerId, conversationId);
        boolean wasDeleted = previous.deleted();
        Map<String, Slot> slots = new LinkedHashMap<>(wasDeleted ? Map.of() : previous.slots());
        recordBuyerSlot(slots, query);

        if (wasDeleted) {
            // 删除后重新生成摘要时只以删除之后的新对话为起点，不复活旧摘要。
            clearPendingEvicted(tenantId, customerId, conversationId);
        }
        List<SessionStore.Turn> freshEvicted = wasDeleted ? List.of() : filterPreservedTurns(
                tenantId, customerId, conversationId, evicted);
        List<SessionStore.Turn> pending = wasDeleted ? new ArrayList<>()
                : readPendingEvicted(tenantId, customerId, conversationId);
        if (freshEvicted != null && !freshEvicted.isEmpty()) {
            pending.addAll(freshEvicted);
        }

        String summary = wasDeleted ? "" : previous.summary();
        String status = wasDeleted ? "ACTIVE" : previous.status();
        int promptTokens = 0;
        int completionTokens = 0;
        if (isSummaryFault(tenantId, customerId, conversationId)) {
            summary = fallbackSummary(slots);
            status = "FALLBACK_TRUNCATED";
            clearPendingEvicted(tenantId, customerId, conversationId);
        } else if (wasDeleted || summary.isBlank()) {
            // 删除后或首轮：先给出确定性摘要（0 token），不调用摘要模型。
            summary = initialSummary(slots, query);
            status = "ACTIVE";
            if (pending.size() >= SUMMARY_BATCH_MESSAGES) {
                SummaryOutcome outcome = summarizeWithFallback(summary, pending, query, answer, slots);
                promptTokens = outcome.promptTokens();
                completionTokens = outcome.completionTokens();
                summary = outcome.text();
                status = outcome.status();
                pending.clear();
            }
        } else if (pending.size() >= SUMMARY_BATCH_MESSAGES) {
            SummaryOutcome outcome = summarizeWithFallback(summary, pending, query, answer, slots);
            promptTokens = outcome.promptTokens();
            completionTokens = outcome.completionTokens();
            summary = outcome.text();
            status = outcome.status();
            pending.clear();
        }
        if (!wasDeleted && summary != null && !summary.isBlank()) {
            writePendingEvicted(tenantId, customerId, conversationId, pending);
        }
        if (summary == null || summary.isBlank()) {
            summary = fallbackSummary(slots);
            status = "FALLBACK_TRUNCATED";
        }
        MemoryState next = new MemoryState(conversationId, cleanSummary(summary), slots, status, false,
                Instant.now().toString());
        writeState(tenantId, customerId, conversationId, next);
        addUsage(tenantId, customerId, conversationId, promptTokens, completionTokens);
        return new MemoryUpdate(promptTokens, completionTokens);
    }

    private SummaryOutcome summarizeWithFallback(String previousSummary, List<SessionStore.Turn> pending,
                                                 String query, String answer, Map<String, Slot> slots) {
        try {
            SummaryOutcome outcome = summarize(previousSummary, pending, query, answer, slots);
            if (outcome.text().isBlank()) {
                return new SummaryOutcome(fallbackSummary(slots), "FALLBACK_TRUNCATED",
                        outcome.promptTokens(), outcome.completionTokens());
            }
            return outcome;
        } catch (RuntimeException failure) {
            log.warn("会话摘要生成失败，降级为截断摘要: {}", failure.getMessage());
            return new SummaryOutcome(fallbackSummary(slots), "FALLBACK_TRUNCATED", 0, 0);
        }
    }

    private List<SessionStore.Turn> filterPreservedTurns(String tenantId, String customerId, String conversationId,
                                                         List<SessionStore.Turn> evicted) {
        if (evicted == null || evicted.isEmpty()) {
            return List.of();
        }
        Set<String> preserved = new HashSet<>();
        try {
            String body = redis.opsForValue().get(preservedKey(tenantId, customerId, conversationId));
            if (body != null && !body.isBlank()) {
                preserved.addAll(mapper.readValue(body, List.class));
            }
        } catch (Exception failure) {
            log.warn("读取删除前保留窗口失败: {}", failure.getMessage());
        }
        if (preserved.isEmpty()) {
            return new ArrayList<>(evicted);
        }
        List<SessionStore.Turn> kept = new ArrayList<>();
        for (SessionStore.Turn turn : evicted) {
            if (turn == null) {
                continue;
            }
            if (!preserved.contains(turnHash(turn))) {
                kept.add(turn);
            }
        }
        return kept;
    }

    private List<SessionStore.Turn> readPendingEvicted(String tenantId, String customerId, String conversationId) {
        try {
            String body = redis.opsForValue().get(pendingKey(tenantId, customerId, conversationId));
            if (body == null || body.isBlank()) {
                return new ArrayList<>();
            }
            SessionStore.Turn[] parsed = mapper.readValue(body, SessionStore.Turn[].class);
            return new ArrayList<>(List.of(parsed));
        } catch (Exception failure) {
            log.warn("读取待摘要轮次失败: {}", failure.getMessage());
            return new ArrayList<>();
        }
    }

    private void writePendingEvicted(String tenantId, String customerId, String conversationId,
                                     List<SessionStore.Turn> pending) {
        try {
            String key = pendingKey(tenantId, customerId, conversationId);
            if (pending == null || pending.isEmpty()) {
                redis.delete(key);
            } else {
                redis.opsForValue().set(key, mapper.writeValueAsString(pending), properties.agent().sessionTtl());
            }
        } catch (Exception failure) {
            log.warn("写入待摘要轮次失败: {}", failure.getMessage());
        }
    }

    private void clearPendingEvicted(String tenantId, String customerId, String conversationId) {
        try {
            redis.delete(pendingKey(tenantId, customerId, conversationId));
        } catch (Exception failure) {
            log.warn("清理待摘要轮次失败: {}", failure.getMessage());
        }
    }

    private static String turnHash(SessionStore.Turn turn) {
        return Integer.toHexString((turn.role() + "\u0000" + turn.text()).hashCode());
    }

    private static String initialSummary(Map<String, Slot> slots, String query) {
        String orderNo = slots == null ? null : textOf(slots.get("orderNo"));
        if (orderNo != null) {
            return "较早对话：买家咨询订单 " + orderNo + " 的售后事项。";
        }
        StringBuilder text = new StringBuilder("较早对话：买家咨询售后事项");
        if (slots != null && !slots.isEmpty()) {
            text.append("，已知");
            boolean first = true;
            for (Map.Entry<String, Slot> entry : slots.entrySet()) {
                if (!first) {
                    text.append("；");
                }
                first = false;
                text.append(displayLabel(entry.getKey())).append(' ')
                        .append(displayValue(entry.getKey(), entry.getValue().value()));
            }
        } else if (query != null && !query.isBlank()) {
            text.append("，最近一次留言：" ).append(query.length() > 40 ? query.substring(0, 40) : query);
        }
        return text.append('。').toString();
    }

    private SummaryOutcome summarize(String previousSummary, List<SessionStore.Turn> evicted,
                                     String query, String answer, Map<String, Slot> slots) {
        StringBuilder dialogue = new StringBuilder();
        if (previousSummary != null && !previousSummary.isBlank()) {
            dialogue.append("已有摘要：").append(previousSummary).append('\n');
        }
        if (evicted != null && !evicted.isEmpty()) {
            for (SessionStore.Turn turn : evicted) {
                if (turn == null || turn.text() == null || turn.text().isBlank()) {
                    continue;
                }
                dialogue.append("user".equals(turn.role()) ? "买家：" : "助手：")
                        .append(turn.text()).append('\n');
            }
        } else {
            if (query != null && !query.isBlank()) {
                dialogue.append("买家：").append(query).append('\n');
            }
            if (answer != null && !answer.isBlank()) {
                dialogue.append("助手：").append(answer).append('\n');
            }
        }
        if (!slots.isEmpty()) {
            dialogue.append("业务查询确认的槽位：");
            boolean first = true;
            for (Map.Entry<String, Slot> entry : slots.entrySet()) {
                if (!entry.getValue().trusted()) {
                    continue;
                }
                if (!first) {
                    dialogue.append("；");
                }
                first = false;
                dialogue.append(entry.getKey()).append('=').append(entry.getValue().value());
            }
            dialogue.append('\n');
        }
        String system = "你是电商售后会话摘要器。请用不超过 120 字的中文概括较早对话，"
                + "保留订单号、订单与退款状态、地址变更等关键事实。只输出摘要正文，不要编造未出现的信息，"
                + "不要输出工具名、字段名或任何内部标记。";
        String user = "请概括下列较早对话：\n" + dialogue;
        LlmTypes.Reply reply = llm.complete(new LlmTypes.Request(
                List.of(LlmTypes.Message.system(system), LlmTypes.Message.user(user)), List.of(),
                properties.llm().temperature()));
        String text = reply == null ? "" : cleanSummary(reply.content());
        if (text.isBlank()) {
            return new SummaryOutcome("", "FALLBACK_TRUNCATED",
                    reply == null ? 0 : reply.promptTokens(), reply == null ? 0 : reply.completionTokens());
        }
        return new SummaryOutcome(text, "ACTIVE",
                reply.promptTokens(), reply.completionTokens());
    }

    private void recordBuyerSlot(Map<String, Slot> slots, String query) {
        String latest = lastOrderNo(query);
        if (latest == null) {
            return;
        }
        Slot existing = slots.get("orderNo");
        if (existing == null) {
            slots.put("orderNo", new Slot(latest, "buyer", false));
        } else if (!existing.trusted()) {
            slots.put("orderNo", new Slot(latest, "buyer", false));
        }
    }

    private static String fallbackSummary(Map<String, Slot> slots) {
        StringBuilder text = new StringBuilder("较早对话已截断保留；关键槽位：");
        if (slots == null || slots.isEmpty()) {
            return text.append("待补充。").toString();
        }
        boolean first = true;
        for (Map.Entry<String, Slot> entry : slots.entrySet()) {
            if (!first) {
                text.append("；");
            }
            first = false;
            text.append(displayLabel(entry.getKey())).append(' ')
                    .append(displayValue(entry.getKey(), entry.getValue().value()));
        }
        return text.append('。').toString();
    }

    private static String cleanSummary(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.replaceAll("\\s+", " ").trim();
        for (Map.Entry<String, String> display : ENUM_DISPLAY.entrySet()) {
            text = text.replace(display.getKey(), display.getValue());
        }
        for (String marker : LEAK_MARKERS) {
            text = text.replace(marker, "");
            text = text.replace(marker.toLowerCase(), "");
        }
        text = text.replace("orderNo", "订单号")
                .replace("orderStatus", "订单状态")
                .replace("refundStatus", "退款状态")
                .replace("amountFen", "金额")
                .replace("address", "地址");
        for (String claim : COMPLETION_CLAIMS) {
            text = text.replace(claim, completionReplacement(claim));
        }
        if (text.length() > 400) {
            text = text.substring(0, 400);
        }
        return text.trim();
    }

    private static String completionReplacement(String claim) {
        return switch (claim) {
            case "已到账" -> "到账待确认";
            case "已退款" -> "退款待确认";
            case "已放行" -> "放行待确认";
            case "审批通过", "已通过审批" -> "审批待确认";
            default -> "待人工审批";
        };
    }

    private static String displayLabel(String field) {
        if (field == null) {
            return "其他信息";
        }
        return SLOT_LABELS.getOrDefault(field, "其他信息");
    }

    private static String displayValue(String field, String value) {
        if (value == null) {
            return "";
        }
        String mapped = ENUM_DISPLAY.get(value);
        String text = mapped == null ? value : mapped;
        if ("amountFen".equals(field)) {
            try {
                long fen = Long.parseLong(text.trim());
                return "¥" + String.format(java.util.Locale.ROOT, "%.2f", fen / 100.0d);
            } catch (NumberFormatException notAmount) {
                return text;
            }
        }
        return text;
    }

    private static String textOf(Slot slot) {
        return slot == null || slot.value() == null || slot.value().isBlank() ? null : slot.value();
    }

    // ── 工具结果 → 可信槽位 + 长结果检查点 ─────────────────────────────────

    /**
     * 工具执行后调用：业务查询返回优先覆盖买家自述槽位；长结果原文落检查点，只回关键字段给模型。
     */
    public ToolOutput processToolResult(String tenantId, String customerId, String conversationId,
                                        ToolName tool, ToolStatus status, String json) {
        if (json == null || json.isBlank()) {
            return new ToolOutput(json, null, false);
        }
        String checkpointId = null;
        boolean truncated = false;
        try {
            if ((status == ToolStatus.OK || status == ToolStatus.PENDING_APPROVAL)
                    && json.length() > CHECKPOINT_THRESHOLD) {
                checkpointId = saveCheckpoint(tenantId, customerId, conversationId, tool, json);
                truncated = checkpointId != null;
            }
        } catch (RuntimeException failure) {
            log.warn("保存检查点失败，退回完整工具结果: {}", failure.getMessage());
        }
        if (status == ToolStatus.OK || status == ToolStatus.PENDING_APPROVAL) {
            try {
                recordToolSlots(tenantId, customerId, conversationId, tool, json);
            } catch (RuntimeException failure) {
                log.warn("更新业务槽位失败: {}", failure.getMessage());
            }
        }
        if (!truncated) {
            return new ToolOutput(json, null, false);
        }
        String compact = compactToolResult(tool, status, json, checkpointId);
        return new ToolOutput(compact, checkpointId, true);
    }

    private String compactToolResult(ToolName tool, ToolStatus status, String json, String checkpointId) {
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode payload = root.path("payload");
            LinkedHashMap<String, Object> compact = new LinkedHashMap<>();
            compact.put("tool", tool == null ? root.path("tool").asText("") : tool.apiName());
            compact.put("status", status == null ? root.path("status").asText("") : status.name());
            if (root.hasNonNull("message")) {
                compact.put("message", root.path("message").asText());
            }
            compact.put("truncated", true);
            compact.put("checkpointId", checkpointId);
            compact.put("readbackHint", "完整原始结果已存检查点，可按关键词或分页回读。");
            compact.put("payload", compactPayload(tool, payload));
            return mapper.writeValueAsString(compact);
        } catch (Exception failure) {
            return json;
        }
    }

    private Map<String, Object> compactPayload(ToolName tool, JsonNode payload) {
        LinkedHashMap<String, Object> compact = new LinkedHashMap<>();
        if (payload == null || payload.isMissingNode() || payload.isNull()) {
            return compact;
        }
        if (tool == ToolName.QUERY_ORDER_DETAIL) {
            copy(payload, compact, "orderNo", "amountFen", "status", "categoryName", "serviceFlags",
                    "refundReview", "payoutBoundary");
            if (payload.hasNonNull("address")) {
                JsonNode address = payload.path("address");
                compact.put("address", Map.of(
                        "province", address.path("province").asText(""),
                        "city", address.path("city").asText(""),
                        "district", address.path("district").asText(""),
                        "detailAddress", address.path("detailAddress").asText(""),
                        "receiverPhone", address.path("receiverPhone").asText("")));
            }
            return compact;
        }
        if (tool == ToolName.QUERY_LOGISTICS) {
            copy(payload, compact, "orderNo", "cpName", "trackingNo");
            JsonNode nodes = payload.path("nodes");
            if (nodes.isArray()) {
                List<Map<String, Object>> tail = new ArrayList<>();
                int from = Math.max(0, nodes.size() - 3);
                for (int i = from; i < nodes.size(); i++) {
                    JsonNode node = nodes.get(i);
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                    copy(node, row, "time", "description");
                    tail.add(row);
                }
                compact.put("recentNodes", tail);
            }
            return compact;
        }
        if (tool == ToolName.APPLY_REFUND) {
            copy(payload, compact, "refundId", "orderNo", "amountFen", "status", "reason");
            return compact;
        }
        if (tool == ToolName.MODIFY_DELIVERY_ADDRESS) {
            copy(payload, compact, "orderNo", "addressVersion");
            JsonNode after = payload.path("after");
            if (after.isObject()) {
                compact.put("after", Map.of(
                        "province", after.path("province").asText(""),
                        "city", after.path("city").asText(""),
                        "district", after.path("district").asText(""),
                        "detailAddress", after.path("detailAddress").asText(""),
                        "receiverPhone", after.path("receiverPhone").asText("")));
            }
            return compact;
        }
        if (payload.isObject()) {
            copy(payload, compact, "orderNo", "amountFen", "status", "eligible", "reason",
                    "requiresHumanApproval", "refundId");
        }
        return compact;
    }

    private static void copy(JsonNode source, Map<String, Object> target, String... fields) {
        for (String field : fields) {
            JsonNode value = source.path(field);
            if (value.isMissingNode() || value.isNull()) {
                continue;
            }
            if (value.isValueNode()) {
                target.put(field, value.asText());
            } else {
                target.put(field, value);
            }
        }
    }

    private void recordToolSlots(String tenantId, String customerId, String conversationId,
                                 ToolName tool, String json) {
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (Exception malformed) {
            log.warn("解析工具结果失败，跳过槽位更新: {}", malformed.getMessage());
            return;
        }
        JsonNode payload = root.path("payload");
        if (!payload.isObject()) {
            return;
        }
        MemoryState previous = getState(tenantId, customerId, conversationId);
        boolean wasDeleted = previous.deleted();
        Map<String, Slot> slots = new LinkedHashMap<>(wasDeleted ? Map.of() : previous.slots());
        String summary = wasDeleted ? "" : previous.summary();
        String status = wasDeleted ? "EMPTY" : previous.status();
        String orderNo = text(payload, "orderNo");
        if (orderNo != null) {
            putTrusted(slots, "orderNo", orderNo);
        }
        switch (tool) {
            case QUERY_ORDER_DETAIL -> {
                putTrusted(slots, "orderStatus", text(payload, "status"));
                putTrusted(slots, "amountFen", text(payload, "amountFen"));
                String address = formatAddress(payload.path("address"));
                if (address != null) {
                    putTrusted(slots, "address", address);
                }
                JsonNode refundReview = payload.path("refundReview");
                if (!refundReview.isMissingNode() && !refundReview.isNull()) {
                    String refundStatus = refundReview.isTextual() ? refundReview.asText()
                            : text(refundReview, "status");
                    putTrusted(slots, "refundStatus", refundStatus);
                }
            }
            case QUERY_LOGISTICS -> {
                putTrusted(slots, "cpName", text(payload, "cpName"));
                putTrusted(slots, "trackingNo", text(payload, "trackingNo"));
                JsonNode nodes = payload.path("nodes");
                if (nodes.isArray() && !nodes.isEmpty()) {
                    JsonNode latest = nodes.get(nodes.size() - 1);
                    String description = text(latest, "description");
                    if (description != null) {
                        putTrusted(slots, "logisticsLatest", description);
                    }
                }
            }
            case APPLY_REFUND -> {
                putTrusted(slots, "refundId", text(payload, "refundId"));
                String refundStatus = text(payload, "status");
                putTrusted(slots, "refundStatus", refundStatus == null ? "PENDING_REVIEW" : refundStatus);
                putTrusted(slots, "orderStatus", "REFUNDING");
                putTrusted(slots, "amountFen", text(payload, "amountFen"));
            }
            case MODIFY_DELIVERY_ADDRESS -> {
                String address = formatAddress(payload.path("after"));
                if (address != null) {
                    putTrusted(slots, "address", address);
                }
                putTrusted(slots, "addressVersion", text(payload, "addressVersion"));
            }
            default -> {
                // checkRefundEligibility / proposeRefund 是只读判断，不把提案当退款状态。
            }
        }
        MemoryState next = new MemoryState(conversationId, summary, slots, status, false,
                Instant.now().toString());
        writeState(tenantId, customerId, conversationId, next);
    }

    private static void putTrusted(Map<String, Slot> slots, String field, String value) {
        if (field == null || value == null || value.isBlank()) {
            return;
        }
        slots.put(field, new Slot(value, "business_query", true));
    }

    private static String formatAddress(JsonNode address) {
        if (address == null || !address.isObject()) {
            return null;
        }
        String text = (address.path("province").asText("") + address.path("city").asText("")
                + address.path("district").asText("") + " " + address.path("detailAddress").asText("")).trim();
        if (text.isBlank()) {
            return null;
        }
        String masked = maskPhones(text);
        String phone = address.path("receiverPhone").asText("");
        if (!phone.isBlank()) {
            masked = masked + "（" + maskPhones(phone) + "）";
        }
        return masked;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText("");
        return text.isBlank() ? null : text;
    }

    private static String maskPhones(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        Matcher matcher = PHONE.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String phone = matcher.group(1);
            String masked = phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
            matcher.appendReplacement(out, masked);
        }
        matcher.appendTail(out);
        return out.toString();
    }

    // ── 检查点 ────────────────────────────────────────────────────────────

    private String saveCheckpoint(String tenantId, String customerId, String conversationId,
                                  ToolName tool, String json) {
        List<Checkpoint> checkpoints = readCheckpoints(tenantId, customerId, conversationId);
        String id = "cp-" + UUID.randomUUID().toString().substring(0, 8);
        String orderNo = checkpointOrderNo(json);
        Checkpoint checkpoint = new Checkpoint(id, tool == null ? "" : tool.apiName(),
                orderNo == null ? "" : orderNo, Instant.now().toString(),
                json.getBytes(StandardCharsets.UTF_8).length, json);
        checkpoints.add(0, checkpoint);
        if (checkpoints.size() > MAX_CHECKPOINTS) {
            checkpoints = new ArrayList<>(checkpoints.subList(0, MAX_CHECKPOINTS));
        }
        try {
            redis.opsForValue().set(checkpointsKey(tenantId, customerId, conversationId),
                    mapper.writeValueAsString(checkpoints), properties.agent().sessionTtl());
            return id;
        } catch (Exception failure) {
            log.warn("写入检查点失败: {}", failure.getMessage());
            return null;
        }
    }

    private List<Checkpoint> readCheckpoints(String tenantId, String customerId, String conversationId) {
        try {
            String body = redis.opsForValue().get(checkpointsKey(tenantId, customerId, conversationId));
            if (body == null || body.isBlank()) {
                return new ArrayList<>();
            }
            Checkpoint[] parsed = mapper.readValue(body, Checkpoint[].class);
            return new ArrayList<>(List.of(parsed));
        } catch (Exception failure) {
            log.warn("读取检查点失败，按空列表处理: {}", failure.getMessage());
            return new ArrayList<>();
        }
    }

    private String checkpointOrderNo(String json) {
        try {
            JsonNode root = mapper.readTree(json).path("payload");
            String orderNo = root.path("orderNo").asText("");
            return orderNo.isBlank() ? null : orderNo;
        } catch (Exception ignored) {
            return null;
        }
    }

    public CheckpointPage checkpoints(String tenantId, String customerId, String conversationId,
                                      String keyword, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, 50));
        String needle = keyword == null ? "" : keyword.trim().toLowerCase();
        List<Checkpoint> all = readCheckpoints(tenantId, customerId, conversationId);
        List<CheckpointSummary> filtered = new ArrayList<>();
        for (Checkpoint checkpoint : all) {
            if (!needle.isEmpty()) {
                String haystack = (checkpoint.tool() + "\n" + checkpoint.orderNo() + "\n"
                        + checkpoint.payload()).toLowerCase();
                if (!haystack.contains(needle)) {
                    continue;
                }
            }
            String preview = checkpoint.payload() == null ? ""
                    : (checkpoint.payload().length() <= 160 ? checkpoint.payload()
                    : checkpoint.payload().substring(0, 160));
            filtered.add(new CheckpointSummary(checkpoint.id(), checkpoint.tool(), checkpoint.orderNo(),
                    checkpoint.createdAt(), checkpoint.bytes(), preview));
        }
        int from = Math.min(filtered.size(), safePage * safeSize);
        int to = Math.min(filtered.size(), from + safeSize);
        return new CheckpointPage(List.copyOf(filtered.subList(from, to)), safePage, safeSize, filtered.size());
    }

    public Optional<Checkpoint> checkpoint(String tenantId, String customerId, String conversationId,
                                           String checkpointId) {
        if (checkpointId == null || checkpointId.isBlank()) {
            return Optional.empty();
        }
        return readCheckpoints(tenantId, customerId, conversationId).stream()
                .filter(checkpoint -> checkpointId.equals(checkpoint.id()))
                .findFirst();
    }

    // ── 删除与审计 ─────────────────────────────────────────────────────────

    public MemoryState deleteSummary(String tenantId, String customerId, String conversationId) {
        snapshotPreservedWindow(tenantId, customerId, conversationId);
        clearPendingEvicted(tenantId, customerId, conversationId);
        MemoryState deleted = new MemoryState(conversationId, "", new LinkedHashMap<>(), "DELETED",
                true, Instant.now().toString());
        writeState(tenantId, customerId, conversationId, deleted);
        publishDeleteAudit(tenantId, customerId, conversationId);
        return deleted;
    }

    /**
     * 删除摘要时记下当前原文窗口的指纹：删除后这些轮次陆续被挤出窗口时不再进入新摘要，
     * 避免从已删除摘要覆盖过的旧原文里“复活”摘要内容；删除后的新轮次不受影响。
     */
    private void snapshotPreservedWindow(String tenantId, String customerId, String conversationId) {
        if (sessionStore == null) {
            return;
        }
        try {
            SessionStore.Session session = sessionStore.load(tenantId, customerId, conversationId);
            if (session == null || session.turns() == null || session.turns().isEmpty()) {
                return;
            }
            List<String> hashes = new ArrayList<>();
            for (SessionStore.Turn turn : session.turns()) {
                if (turn != null) {
                    hashes.add(turnHash(turn));
                }
            }
            if (!hashes.isEmpty()) {
                redis.opsForValue().set(preservedKey(tenantId, customerId, conversationId),
                        mapper.writeValueAsString(hashes), properties.agent().sessionTtl());
            }
        } catch (Exception failure) {
            log.warn("记录删除前原文窗口失败: {}", failure.getMessage());
        }
    }

    private void publishDeleteAudit(String tenantId, String customerId, String conversationId) {
        try {
            TenantContext.Identity identity = TenantContext.present() ? TenantContext.current() : null;
            String actor = identity == null || identity.actor() == null || identity.actor().isBlank()
                    ? AuditActions.SYSTEM_ACTOR : identity.actor();
            LinkedHashMap<String, Object> body = new LinkedHashMap<>();
            body.put("action", AuditActions.SUMMARY_DELETE);
            body.put("objectType", "conversation");
            body.put("objectId", conversationId);
            body.put("detail", "conversation=" + conversationId
                    + " result=DELETED checkpointsRetained=true");
            GatewayProperties.BizMock config = properties.bizmock();
            HttpRequest request = HttpRequest.newBuilder(URI.create(config.baseUrl() + "/api/audit"))
                    .timeout(config.readTimeout())
                    .header("Content-Type", "application/json")
                    .header("X-Internal-Token", config.internalToken())
                    .header("X-Tenant-Id", tenantId)
                    .header("X-Customer-Id", customerId == null ? "" : customerId)
                    .header("X-Actor", actor)
                    .header("X-Actor-Authenticated", "true")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                log.warn("写入摘要删除审计失败 status={} body={}", response.statusCode(), response.body());
            }
        } catch (Exception failure) {
            log.warn("写入摘要删除审计异常: {}", failure.getMessage());
        }
    }

    // ── 故障注入（评测） ───────────────────────────────────────────────────

    public void setSummaryFault(String tenantId, String customerId, String conversationId, boolean enabled) {
        try {
            String key = faultKey(tenantId, customerId, conversationId);
            if (enabled) {
                redis.opsForValue().set(key, "1", properties.agent().sessionTtl());
            } else {
                redis.delete(key);
            }
        } catch (Exception failure) {
            log.warn("设置摘要故障开关失败: {}", failure.getMessage());
        }
    }

    private boolean isSummaryFault(String tenantId, String customerId, String conversationId) {
        try {
            return "1".equals(redis.opsForValue().get(faultKey(tenantId, customerId, conversationId)));
        } catch (Exception failure) {
            return false;
        }
    }

    // ── 工具方法 ───────────────────────────────────────────────────────────

    public static String lastOrderNo(String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        Matcher matcher = ORDER_NO.matcher(query);
        String latest = null;
        while (matcher.find()) {
            latest = matcher.group(1);
        }
        return latest;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String stateKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId);
    }

    private static String usageKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId) + ":usage";
    }

    private static String checkpointsKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId) + ":checkpoints";
    }

    private static String faultKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId) + ":fault";
    }

    private static String pendingKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId) + ":pending";
    }

    private static String preservedKey(String tenantId, String customerId, String conversationId) {
        return base(tenantId, customerId, conversationId) + ":preserved";
    }

    private static String base(String tenantId, String customerId, String conversationId) {
        return "shoppilot:memory:" + tenantId + ":" + customerId + ":" + conversationId;
    }
}

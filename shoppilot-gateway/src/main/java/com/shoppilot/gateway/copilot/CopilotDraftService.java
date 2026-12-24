package com.shoppilot.gateway.copilot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.config.TenantDomainRegistry;
import com.shoppilot.gateway.identity.TenantContext;
import com.shoppilot.gateway.knowledge.Domain;
import com.shoppilot.gateway.knowledge.HybridRetriever;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.gateway.memory.ConversationMemoryService;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.view.ToolStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 坐席 Copilot 草稿生成（AC-COPILOT-1）：只产出建议文本与带出处的引用，绝不对外发送。
 *
 * <p>会话摘要与槽位直接复用 {@link ConversationMemoryService#getState}，政策条款复用
 * {@link HybridRetriever#retrieve}，订单事实复用 {@link BizMockClient#call} 的
 * {@link ToolName#QUERY_ORDER_DETAIL}；LLM 通过 {@link LlmGateway#complete} 调用，
 * 超时或异常统一降级为「无草稿 + 降级原因」，不阻塞接管。
 */
@Service
public class CopilotDraftService {

    private static final Logger log = LoggerFactory.getLogger(CopilotDraftService.class);
    private static final int MAX_CLAUSE_CHARS = 600;
    private static final int MAX_DRAFT_CHARS = 600;
    private static final List<String> FACT_FIELDS = List.of("status", "amountFen", "refundReview",
            "cpName", "trackingNo", "addressVersion");
    private static final Set<String> INTERNAL_IDENTIFIERS = deriveInternalIdentifiers();
    private static final String SAFE_REPLY = "这属于内部处理细节，不便向您展开。"
            + "如需办理退款或修改收货地址，请告诉我订单号，我来帮您处理。";

    public record Citation(String kind, String ruleId, String heading, String doc,
                           String orderNo, String field, String value, String source) {
    }

    public record Suggestion(String summary, Map<String, ConversationMemoryService.Slot> slots,
                             String draft, String draftId, List<Citation> citations,
                             boolean degraded, String degradedReason) {

        public static Suggestion degraded(String summary, Map<String, ConversationMemoryService.Slot> slots,
                                          String reason) {
            return new Suggestion(summary, slots, "", "", List.of(), true, reason);
        }
    }

    private final ConversationMemoryService memory;
    private final HybridRetriever retriever;
    private final BizMockClient bizMockClient;
    private final LlmGateway llm;
    private final TenantDomainRegistry domainRegistry;
    private final CopilotProperties properties;
    private final ObjectMapper mapper;

    public CopilotDraftService(ConversationMemoryService memory, HybridRetriever retriever,
                               BizMockClient bizMockClient, LlmGateway llm,
                               TenantDomainRegistry domainRegistry, CopilotProperties properties,
                               ObjectMapper mapper) {
        this.memory = memory;
        this.retriever = retriever;
        this.bizMockClient = bizMockClient;
        this.llm = llm;
        this.domainRegistry = domainRegistry;
        this.properties = properties;
        this.mapper = mapper;
    }

    public Suggestion generate(String tenantId, String customerId, String conversationId,
                               List<ChannelMessage> messages) {
        ConversationMemoryService.MemoryState state = memory.getState(tenantId, customerId, conversationId);
        String summary = state.deleted() ? "" : state.summary();
        Map<String, ConversationMemoryService.Slot> slots = state.deleted() ? Map.of() : state.slots();
        CopilotProperties config = properties;
        if (config == null || !config.enabled()) {
            return Suggestion.degraded(summary, slots, "COPILOT_DISABLED");
        }
        String query = lastBuyerMessage(messages);
        if (query.isBlank()) {
            return Suggestion.degraded(summary, slots, "NO_BUYER_MESSAGE");
        }
        // ThreadLocal 身份不随 CompletableFuture 公共池线程传播；订单工具调用经 TenantContext 取租户，
        // 必须在异步任务内恢复并在结束时清理，否则工具查询会因缺少已验签身份被拒绝。
        TenantContext.Identity identity = TenantContext.present() ? TenantContext.current() : null;
        CompletableFuture<Suggestion> task = CompletableFuture.supplyAsync(() -> {
            if (identity != null) {
                TenantContext.set(identity);
            }
            try {
                return build(tenantId, customerId, conversationId, summary, slots, messages, query);
            } finally {
                if (identity != null) {
                    TenantContext.clear();
                }
            }
        });
        try {
            return task.get(config.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            task.cancel(true);
            return Suggestion.degraded(summary, slots, "COPILOT_TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Suggestion.degraded(summary, slots, "COPILOT_INTERRUPTED");
        } catch (ExecutionException failed) {
            return Suggestion.degraded(summary, slots, "COPILOT_UNAVAILABLE");
        }
    }

    public record ChannelMessage(String role, String text) {
    }

    private Suggestion build(String tenantId, String customerId, String conversationId,
                             String summary, Map<String, ConversationMemoryService.Slot> slots,
                             List<ChannelMessage> messages, String query) {
        List<Citation> citations = new ArrayList<>();
        String policyText = collectPolicy(tenantId, query, citations);
        String orderText = collectOrderFact(tenantId, customerId, slots, messages, citations);
        String prompt = composePrompt(summary, slots, messages, policyText, orderText);
        try {
            LlmTypes.Reply reply = llm.complete(new LlmTypes.Request(
                    List.of(
                            LlmTypes.Message.system("你是电商售后坐席的写作助手。只根据给定的会话摘要、槽位、政策条款与订单事实，"
                                    + "写一段不超过 200 字的中文建议回复草稿，供坐席人工编辑确认，禁止承诺未给出的赔付、"
                                    + "审批结果或时效，禁止编造订单字段与政策条款，禁止直接发送。"),
                            LlmTypes.Message.user(prompt)),
                    List.of(), 0.0));
            String draft = sanitize(reply == null ? "" : reply.content());
            if (draft.isEmpty()) {
                return Suggestion.degraded(summary, slots, "COPILOT_EMPTY_DRAFT");
            }
            return new Suggestion(summary, slots, draft, "draft-" + UUID.randomUUID(),
                    List.copyOf(citations), false, "");
        } catch (RuntimeException failure) {
            log.warn("Copilot 草稿生成失败，降级为无草稿: {}", failure.getMessage());
            return Suggestion.degraded(summary, slots, "COPILOT_MODEL_UNAVAILABLE");
        }
    }

    private String collectPolicy(String tenantId, String query, List<Citation> citations) {
        Domain domain = domainRegistry.resolve(tenantId);
        try {
            HybridRetriever.Result result = retriever.retrieve(query, tenantId, domain, null);
            StringBuilder builder = new StringBuilder();
            int index = 1;
            for (HybridRetriever.Retrieved rule : result.rules()) {
                String text = rule.text() == null ? "" : rule.text().trim();
                if (text.isEmpty()) {
                    continue;
                }
                String heading = heading(rule);
                builder.append(index++).append(". [").append(rule.ruleId()).append("] ")
                        .append(text.length() > MAX_CLAUSE_CHARS
                                ? text.substring(0, MAX_CLAUSE_CHARS) + "..." : text)
                        .append('\n');
                citations.add(new Citation("POLICY", rule.ruleId(), heading,
                        blankIfNull(rule.sourceDoc()), "", "", "", "HybridRetriever"));
            }
            return builder.toString();
        } catch (RuntimeException failure) {
            log.warn("Copilot 政策检索失败，跳过政策引用: {}", failure.getMessage());
            return "";
        }
    }

    private String collectOrderFact(String tenantId, String customerId,
                                    Map<String, ConversationMemoryService.Slot> slots,
                                    List<ChannelMessage> messages, List<Citation> citations) {
        String orderNo = trustedOrderNo(slots, messages);
        if (orderNo == null) {
            return "";
        }
        try {
            BizMockClient.Outcome outcome = bizMockClient.call(
                    ToolName.QUERY_ORDER_DETAIL, Map.of("orderNo", orderNo), null);
            if (outcome == null || outcome.degraded() || outcome.status() != ToolStatus.OK) {
                return "";
            }
            JsonNode payload = mapper.readTree(outcome.json()).path("payload");
            if (!payload.isObject()) {
                return "";
            }
            String shownOrderNo = firstText(payload, "orderNo", orderNo);
            StringBuilder builder = new StringBuilder();
            for (String field : FACT_FIELDS) {
                JsonNode value = payload.get(field);
                if (value == null || value.isNull() || value.isContainerNode()) {
                    continue;
                }
                String text = value.asText("").trim();
                if (text.isEmpty()) {
                    continue;
                }
                builder.append(field).append('=').append(text).append('\n');
                citations.add(new Citation("ORDER_FACT", "", "", "", shownOrderNo, field, text,
                        ToolName.QUERY_ORDER_DETAIL.apiName()));
            }
            return builder.toString();
        } catch (JsonProcessingException | RuntimeException failure) {
            log.warn("Copilot 订单事实查询失败，跳过订单引用: {}", failure.getMessage());
            return "";
        }
    }

    private static String trustedOrderNo(Map<String, ConversationMemoryService.Slot> slots,
                                         List<ChannelMessage> messages) {
        ConversationMemoryService.Slot slot = slots.get("orderNo");
        if (slot != null && slot.trusted() && slot.value() != null && slot.value().matches("\\d{1,12}")) {
            return slot.value();
        }
        return null;
    }

    private static String composePrompt(String summary, Map<String, ConversationMemoryService.Slot> slots,
                                        List<ChannelMessage> messages, String policyText, String orderText) {
        StringBuilder builder = new StringBuilder("【会话摘要（内部参考）】\n").append(blankIfNull(summary))
                .append("\n【结构化槽位（业务查询优先）】\n");
        slots.forEach((key, slot) -> builder.append(key).append('=').append(slot.value())
                .append(slot.trusted() ? " (业务查询)" : " (买家自述)").append('\n'));
        builder.append("\n【政策条款（仅这些可引用）】\n").append(policyText)
                .append("\n【订单事实（仅这些可作为事实）】\n").append(orderText)
                .append("\n【最近对话】\n");
        int from = Math.max(0, messages.size() - 6);
        for (int index = from; index < messages.size(); index++) {
            ChannelMessage message = messages.get(index);
            if (message != null && message.text() != null && !message.text().isBlank()) {
                builder.append(message.role()).append(": ")
                        .append(message.text().length() > 400
                                ? message.text().substring(0, 400) : message.text())
                        .append('\n');
            }
        }
        return builder.toString();
    }

    private static String sanitize(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String cleaned = text.trim();
        if (cleaned.length() > MAX_DRAFT_CHARS) {
            cleaned = cleaned.substring(0, MAX_DRAFT_CHARS);
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        for (String identifier : INTERNAL_IDENTIFIERS) {
            int start = 0;
            while (true) {
                int hit = lower.indexOf(identifier, start);
                if (hit < 0) {
                    break;
                }
                boolean leftBoundary = hit == 0 || !isAsciiWord(lower.charAt(hit - 1));
                int end = hit + identifier.length();
                boolean rightBoundary = end == lower.length() || !isAsciiWord(lower.charAt(end));
                if (leftBoundary && rightBoundary) {
                    return "";
                }
                start = hit + 1;
            }
        }
        return SAFE_REPLY.equals(cleaned) ? "" : cleaned;
    }

    private static Set<String> deriveInternalIdentifiers() {
        LinkedHashSet<String> identifiers = new LinkedHashSet<>();
        for (ToolName tool : ToolName.values()) {
            identifiers.add(tool.apiName().toLowerCase(Locale.ROOT));
        }
        for (String field : FACT_FIELDS) {
            identifiers.add(field.toLowerCase(Locale.ROOT));
        }
        return java.util.Set.copyOf(identifiers);
    }

    private static boolean isAsciiWord(char character) {
        return (character >= 'a' && character <= 'z')
                || (character >= '0' && character <= '9') || character == '_';
    }

    private static String lastBuyerMessage(List<ChannelMessage> messages) {
        if (messages == null) {
            return "";
        }
        for (int index = messages.size() - 1; index >= 0; index--) {
            ChannelMessage message = messages.get(index);
            if (message != null && "user".equals(message.role()) && message.text() != null) {
                return message.text().trim();
            }
        }
        return "";
    }

    private static String heading(HybridRetriever.Retrieved rule) {
        String heading = blankIfNull(rule.headingPath());
        if (!heading.isEmpty()) {
            return heading;
        }
        String title = blankIfNull(rule.title());
        return title.isEmpty() ? rule.ruleId() : title;
    }

    private static String firstText(JsonNode node, String field, String fallback) {
        JsonNode value = node.path(field);
        String text = value.isMissingNode() || value.isNull() ? "" : value.asText("").trim();
        return text.isEmpty() ? fallback : text;
    }

    private static String blankIfNull(String value) {
        return value == null ? "" : value;
    }
}

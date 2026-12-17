package com.shoppilot.gateway.aftercare;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.shoppilot.gateway.agent.BizMockClient;
import com.shoppilot.gateway.agent.ToolDispatcher;
import com.shoppilot.gateway.config.GatewayProperties;
import com.shoppilot.gateway.llm.LlmGateway;
import com.shoppilot.gateway.llm.LlmTypes;
import com.shoppilot.tool.ToolContracts;
import com.shoppilot.tool.ToolName;
import com.shoppilot.tool.view.RefundProposalView;
import com.shoppilot.tool.view.ToolStatus;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * B23 aftercare 只读退款提案编排：有界模型/工具循环，真实经
 * {@link ToolDispatcher} → {@link BizMockClient} → biz-mock 工具端点。
 *
 * <p>刻意不复用既有 chat 状态机：既有 {@code ACTION_REFUND} 的 expectedWrite 仍是
 * {@code applyRefund}，新端点只下发三个只读工具，协议层没有资金写入口；成功/失败/降级
 * 都按真实 dispatch 状态结构化返回，不合成工具结果或提案。
 */
@Service
public class AftercareProposalService {

    private static final String SYSTEM_PROMPT = """
            你是店铺售后助手，只负责生成只读退款提案。必须按以下顺序调用工具，每次只调用一个：
            1. queryOrderDetail：查询订单；
            2. checkRefundEligibility：判断退款资格；
            3. proposeRefund：生成只读退款提案。
            订单号只能使用买家消息中明确出现的订单号；买家未提供订单号时不要调用任何工具，直接请买家提供订单号。
            工具返回结果以真实结果为准，不要猜测或编造。该流程不会提交退款申请，也不能承诺到账时间。
            """;

    private static final Set<ToolName> ALLOWED_TOOLS = EnumSet.copyOf(ToolContracts.AFTERCARE_TOOLS);

    /** 出站/回填模型前剔除的 PII 与身份字段（AC8）。 */
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "tenantId", "customerId", "tenant_id", "customer_id",
            "receiverPhone", "receiverName", "detailAddress",
            "receiver_phone", "receiver_name", "detail_address",
            "address");

    private final LlmGateway llm;
    private final ToolDispatcher dispatcher;
    private final MeterRegistry registry;
    private final ObjectMapper mapper;
    private final int maxToolRounds;
    private final double temperature;

    @Autowired
    public AftercareProposalService(LlmGateway llm, ToolDispatcher dispatcher, MeterRegistry registry,
                                    ObjectMapper mapper, GatewayProperties properties) {
        this(llm, dispatcher, registry, mapper, properties.agent().maxToolRounds(),
                properties.llm().temperature());
    }

    /** 测试缝：显式给有界轮数与温度，避免为了构造服务拉起整套配置。 */
    AftercareProposalService(LlmGateway llm, ToolDispatcher dispatcher, MeterRegistry registry,
                             ObjectMapper mapper, int maxToolRounds, double temperature) {
        this.llm = llm;
        this.dispatcher = dispatcher;
        this.registry = registry;
        this.mapper = mapper;
        this.maxToolRounds = Math.max(3, maxToolRounds);
        this.temperature = temperature;
    }

    public record ProposalRequest(
            @NotBlank(message = "问题不能为空")
            @Size(max = 500, message = "问题太长，上限 500 字，请精简后再问")
            String query) {
    }

    /**
     * 单步时间线（与既有 plan/trace 口吻一致）：status 为真实 dispatch 状态名，
     * 未派发场景使用明确的拒止/缺槽/顺序状态，不伪装成工具结果。
     */
    public record Step(
            int index,
            String tool,
            String label,
            String status,
            boolean degraded,
            boolean fabricated,
            List<String> missingSlots) {
    }

    /** 真实工具响应（已脱敏：无原始手机号/详细地址/tenantId/customerId）。 */
    public record ToolResult(
            int index,
            String tool,
            String status,
            JsonNode response) {
    }

    public record ProposalResponse(
            String outcome,
            boolean degraded,
            String degradedReason,
            List<Step> steps,
            List<ToolResult> toolResults,
            RefundProposalView proposal,
            List<String> reasons,
            String message,
            int ignoredToolCalls,
            int rounds) {
    }

    public ProposalResponse createProposal(ProposalRequest request) {
        String query = request.query();
        List<LlmTypes.Message> messages = new ArrayList<>();
        messages.add(LlmTypes.Message.system(SYSTEM_PROMPT));
        messages.add(LlmTypes.Message.user(query));
        List<Map<String, Object>> tools = ToolContracts.aftercareDescriptors();

        List<Step> steps = new ArrayList<>();
        List<ToolResult> toolResults = new ArrayList<>();
        Set<ToolName> dispatched = EnumSet.noneOf(ToolName.class);
        List<String> eligibilityReasons = new ArrayList<>();
        int ignoredToolCalls = 0;
        int rounds = 0;

        while (rounds < maxToolRounds) {
            LlmTypes.Reply reply = llm.complete(new LlmTypes.Request(List.copyOf(messages), tools, temperature));
            rounds++;
            if (reply == null) {
                break;
            }
            List<LlmTypes.ToolCall> calls = reply.toolCalls() == null ? List.of() : reply.toolCalls();
            if (calls.isEmpty()) {
                return finalWithoutProposal(steps, toolResults, eligibilityReasons, ignoredToolCalls, rounds);
            }
            if (calls.size() > 1) {
                // 沿用 PlanExecuteHandler 语义：只执行第一个，多余调用不执行也不伪造结果，计数器可见。
                registry.counter("shoppilot_llm_multi_tool_calls_total").increment();
                ignoredToolCalls += calls.size() - 1;
            }
            LlmTypes.ToolCall rawCall = calls.get(0);
            ToolName tool = ToolName.fromApiName(rawCall.name());
            if (tool == null) {
                // 走既有 ToolDispatcher unknown 兜底；不把模型给的任意工具名原样回显到响应。
                dispatcher.dispatch(rawCall, null, query);
                steps.add(new Step(steps.size() + 1, "UNKNOWN", null, ToolStatus.UNAVAILABLE.name(),
                        false, false, List.of()));
                ObjectNode unknown = mapper.createObjectNode();
                unknown.put("status", ToolStatus.UNAVAILABLE.name());
                unknown.put("message", "未知工具");
                toolResults.add(new ToolResult(toolResults.size() + 1, "UNKNOWN",
                        ToolStatus.UNAVAILABLE.name(), unknown));
                return new ProposalResponse("UNKNOWN_TOOL", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), "无法识别所需操作，未生成退款提案。",
                        ignoredToolCalls, rounds);
            }
            if (!ALLOWED_TOOLS.contains(tool)) {
                // 协议面没有资金写工具；即使模型点名也绝不 dispatch（尤其 applyRefund）。
                steps.add(new Step(steps.size() + 1, tool.apiName(), null, "TOOL_NOT_ALLOWED",
                        false, false, List.of()));
                return new ProposalResponse("TOOL_NOT_ALLOWED", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), "当前仅支持只读退款提案流程，未执行该操作。",
                        ignoredToolCalls, rounds);
            }
            if (!prerequisitesMet(tool, dispatched)) {
                steps.add(new Step(steps.size() + 1, tool.apiName(), null, "OUT_OF_ORDER",
                        false, false, List.of()));
                return new ProposalResponse("OUT_OF_ORDER", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), "退款提案步骤顺序不完整，未生成退款提案。",
                        ignoredToolCalls, rounds);
            }

            LlmTypes.ToolCall safeCall = sanitizeCall(rawCall, tool);
            ToolDispatcher.Dispatch dispatch = dispatcher.dispatch(safeCall, null, query);
            if (dispatch.unknown()) {
                steps.add(new Step(steps.size() + 1, "UNKNOWN", null, ToolStatus.UNAVAILABLE.name(),
                        false, false, List.of()));
                return new ProposalResponse("UNKNOWN_TOOL", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), "无法识别所需操作，未生成退款提案。",
                        ignoredToolCalls, rounds);
            }
            if (dispatch.needsSlot()) {
                steps.add(new Step(steps.size() + 1, tool.apiName(), null, "SLOT_REQUIRED",
                        false, dispatch.fabricated(), List.copyOf(dispatch.missingSlots())));
                String message = dispatcher.question(tool, dispatch.missingSlots());
                return new ProposalResponse("SLOT_REQUIRED", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), message, ignoredToolCalls, rounds);
            }

            String statusName = dispatch.status() == null
                    ? ToolStatus.UNAVAILABLE.name() : dispatch.status().name();
            JsonNode sanitized = sanitizeToolResponse(parseJson(dispatch.json()));
            steps.add(new Step(steps.size() + 1, tool.apiName(), dispatch.label(), statusName,
                    dispatch.degraded(), false, List.of()));
            toolResults.add(new ToolResult(toolResults.size() + 1, tool.apiName(), statusName, sanitized));

            if (dispatch.degraded()) {
                String message = dispatch.status() == ToolStatus.TIMEOUT
                        ? "业务系统响应超时，未生成退款提案，请稍后重试。"
                        : "业务系统暂时不可用，未生成退款提案，请稍后重试。";
                return new ProposalResponse("DEGRADED", true, statusName, List.copyOf(steps),
                        List.copyOf(toolResults), null, List.of(), message, ignoredToolCalls, rounds);
            }

            dispatched.add(tool);
            if (tool == ToolName.CHECK_REFUND_ELIGIBILITY && dispatch.status() == ToolStatus.OK) {
                collectEligibilityReasons(sanitized, eligibilityReasons);
            }
            if (tool == ToolName.PROPOSE_REFUND) {
                return finishOnProposal(dispatch.status(), sanitized, steps, toolResults,
                        eligibilityReasons, ignoredToolCalls, rounds);
            }

            messages.add(LlmTypes.Message.assistant(reply.content(), List.of(safeCall)));
            messages.add(LlmTypes.Message.tool(safeCall.id(), sanitized.toString()));
        }

        return finalWithoutProposal(steps, toolResults, eligibilityReasons, ignoredToolCalls, rounds);
    }

    private ProposalResponse finishOnProposal(ToolStatus status, JsonNode sanitized, List<Step> steps,
                                              List<ToolResult> toolResults, List<String> eligibilityReasons,
                                              int ignoredToolCalls, int rounds) {
        if (status == ToolStatus.OK) {
            RefundProposalView proposal = parseProposal(sanitized);
            if (proposal != null) {
                return new ProposalResponse("PROPOSED", false, null, List.copyOf(steps),
                        List.copyOf(toolResults), proposal, List.of(),
                        "已生成只读退款提案，实际退款仍需人工审核，到账由支付渠道处理。",
                        ignoredToolCalls, rounds);
            }
            return new ProposalResponse("INCOMPLETE", false, null, List.copyOf(steps),
                    List.copyOf(toolResults), null, List.of(), "未生成有效退款提案。",
                    ignoredToolCalls, rounds);
        }
        if (status == ToolStatus.STATE_NOT_ALLOWED) {
            List<String> reasons = eligibilityReasons.isEmpty()
                    ? List.of("当前订单不满足退款条件") : List.copyOf(eligibilityReasons);
            return new ProposalResponse("INELIGIBLE", false, null, List.copyOf(steps),
                    List.copyOf(toolResults), null, reasons, "当前订单不满足退款条件，未生成退款提案。",
                    ignoredToolCalls, rounds);
        }
        if (status == ToolStatus.NOT_FOUND) {
            return new ProposalResponse("NOT_FOUND", false, null, List.copyOf(steps),
                    List.copyOf(toolResults), null, List.of(), "未找到对应订单，未生成退款提案。",
                    ignoredToolCalls, rounds);
        }
        return new ProposalResponse("INCOMPLETE", false, null, List.copyOf(steps),
                List.copyOf(toolResults), null, List.of(), "未生成退款提案。", ignoredToolCalls, rounds);
    }

    private ProposalResponse finalWithoutProposal(List<Step> steps, List<ToolResult> toolResults,
                                                  List<String> eligibilityReasons, int ignoredToolCalls,
                                                  int rounds) {
        if (steps.isEmpty()) {
            return new ProposalResponse("NO_TOOL_CALL", false, null, List.of(), List.of(), null,
                    List.of(), "未发起工具调用，未生成退款提案。", ignoredToolCalls, rounds);
        }
        if (!eligibilityReasons.isEmpty()) {
            return new ProposalResponse("INELIGIBLE", false, null, List.copyOf(steps),
                    List.copyOf(toolResults), null, List.copyOf(eligibilityReasons),
                    "当前订单不满足退款条件，未生成退款提案。", ignoredToolCalls, rounds);
        }
        boolean anyNotFound = steps.stream().anyMatch(step -> ToolStatus.NOT_FOUND.name().equals(step.status()));
        boolean anyOk = steps.stream().anyMatch(step -> ToolStatus.OK.name().equals(step.status()));
        if (anyNotFound && !anyOk) {
            return new ProposalResponse("NOT_FOUND", false, null, List.copyOf(steps),
                    List.copyOf(toolResults), null, List.of(), "未找到对应订单，未生成退款提案。",
                    ignoredToolCalls, rounds);
        }
        return new ProposalResponse("INCOMPLETE", false, null, List.copyOf(steps),
                List.copyOf(toolResults), null, List.of(), "未完成退款提案流程，未生成退款提案。",
                ignoredToolCalls, rounds);
    }

    private static boolean prerequisitesMet(ToolName tool, Set<ToolName> dispatched) {
        return switch (tool) {
            case QUERY_ORDER_DETAIL -> true;
            case CHECK_REFUND_ELIGIBILITY -> dispatched.contains(ToolName.QUERY_ORDER_DETAIL);
            case PROPOSE_REFUND -> dispatched.contains(ToolName.QUERY_ORDER_DETAIL)
                    && dispatched.contains(ToolName.CHECK_REFUND_ELIGIBILITY);
            default -> false;
        };
    }

    /** 只保留请求契约声明的 orderNo，模型额外塞入的 tenantId/customerId/amountFen 一律丢弃。 */
    private static LlmTypes.ToolCall sanitizeCall(LlmTypes.ToolCall rawCall, ToolName tool) {
        Map<String, Object> raw = rawCall.arguments() == null ? Map.of() : rawCall.arguments();
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (raw.containsKey("orderNo")) {
            arguments.put("orderNo", raw.get("orderNo"));
        }
        return new LlmTypes.ToolCall(rawCall.id(), tool.apiName(), arguments);
    }

    private JsonNode parseJson(String json) {
        if (json == null || json.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode node = mapper.readTree(json);
            return node == null ? mapper.createObjectNode() : node;
        } catch (Exception unparsable) {
            return mapper.createObjectNode();
        }
    }

    private JsonNode sanitizeToolResponse(JsonNode root) {
        if (root == null || root.isNull()) {
            return mapper.createObjectNode();
        }
        JsonNode copy = root.deepCopy();
        scrubSensitive(copy);
        return copy;
    }

    private static void scrubSensitive(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (String key : SENSITIVE_KEYS) {
                object.remove(key);
            }
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                scrubSensitive(fields.next().getValue());
            }
        } else if (node instanceof ArrayNode array) {
            for (JsonNode child : array) {
                scrubSensitive(child);
            }
        }
    }

    private static void collectEligibilityReasons(JsonNode sanitized, List<String> eligibilityReasons) {
        JsonNode payload = sanitized.path("payload");
        if (payload.isMissingNode() || payload.isNull() || payload.path("eligible").asBoolean(true)) {
            return;
        }
        JsonNode reasons = payload.path("reasons");
        if (reasons.isArray()) {
            for (JsonNode reason : reasons) {
                if (reason.isTextual() && !reason.asText().isBlank()) {
                    eligibilityReasons.add(reason.asText());
                }
            }
        }
        if (eligibilityReasons.isEmpty()) {
            eligibilityReasons.add("当前订单不满足退款条件");
        }
    }

    private RefundProposalView parseProposal(JsonNode sanitized) {
        JsonNode payload = sanitized.path("payload");
        if (payload.isMissingNode() || payload.isNull() || !payload.isObject()) {
            return null;
        }
        try {
            RefundProposalView proposal = mapper.treeToValue(payload, RefundProposalView.class);
            if (proposal == null || !proposal.eligible() || !proposal.requiresHumanApproval()
                    || proposal.amountFen() <= 0
                    || proposal.nextAction() == null || proposal.nextAction().isBlank()
                    || proposal.disclaimer() == null || proposal.disclaimer().isBlank()
                    || proposal.policyVersion() == null || proposal.policyVersion().isBlank()) {
                return null;
            }
            return proposal;
        } catch (Exception malformed) {
            return null;
        }
    }
}

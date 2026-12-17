package com.shoppilot.tool;

import java.util.Arrays;

/**
 * 工具名即下发给模型的 function name。
 *
 * <p>前四个是既有聊天业务动作工具（带 {@link Intent}，进入 {@code actionDescriptors()}）；
 * 后两个是 B23 aftercare 只读链路的工具（{@code intent == null}，只由独立端点下发，
 * 不扩大既有 chat 工具面、不新增意图、不进入写幂等/HITL 闸门）。
 */
public enum ToolName {
    QUERY_ORDER_DETAIL("queryOrderDetail", Intent.ACTION_ORDER, ToolRiskTier.READ_ONLY, "查询指定订单的状态、金额、品类与服务标"),
    QUERY_LOGISTICS("queryLogistics", Intent.ACTION_LOGISTICS, ToolRiskTier.READ_ONLY, "查询指定订单的物流公司与实时轨迹节点"),
    MODIFY_DELIVERY_ADDRESS("modifyDeliveryAddress", Intent.ACTION_ADDRESS, ToolRiskTier.LOW_RISK_WRITE, "修改指定订单的收货地址，仅未发货订单允许"),
    APPLY_REFUND("applyRefund", Intent.ACTION_REFUND, ToolRiskTier.MONEY_WRITE, "为指定订单发起退款申请"),
    CHECK_REFUND_ELIGIBILITY("checkRefundEligibility", null, ToolRiskTier.READ_ONLY,
            "判断指定订单是否符合退款资格规则；只读，不创建退款申请"),
    PROPOSE_REFUND("proposeRefund", null, ToolRiskTier.READ_ONLY,
            "为指定订单生成只读退款提案；不提交退款申请，仍需人工审核");

    private final String apiName;
    private final Intent intent;
    private final ToolRiskTier riskTier;
    private final String description;

    ToolName(String apiName, Intent intent, ToolRiskTier riskTier, String description) {
        this.apiName = apiName;
        this.intent = intent;
        this.riskTier = riskTier;
        this.description = description;
    }

    public String apiName() {
        return apiName;
    }

    public Intent intent() {
        return intent;
    }

    /** 爆炸半径的静态契约元数据（ADR 0072 H3）；执行强制点仍在运行时，不由模型判断。 */
    public ToolRiskTier riskTier() {
        return riskTier;
    }

    /** 是否 HITL 级风险；与既有 ADR 0047 审批判据保持同一结论。 */
    public boolean requiresHitl() {
        return riskTier == ToolRiskTier.MONEY_WRITE || riskTier == ToolRiskTier.IRREVERSIBLE_WRITE;
    }

    public String description() {
        return description;
    }

    /**
     * 该动作是否需要人工审批（ADR 0047）。判据是「**不可逆或涉及资金**」，不是「是否写库」——
     * 所以 {@link #MODIFY_DELIVERY_ADDRESS}（写 {@code address_history}、有版本、可再改回）不入闸门，
     * 而 {@link #APPLY_REFUND} 入闸门。声明式挂在这里（与 {@link #intent()} 同层），强制点在 biz-mock
     * （状态真相的所有者）；下次给别的动作加闸门是加一行分类，不是重设计。
     *
     * <p>先例是 {@code IdempotencyService.isWrite(ToolName)} —— 但那是"是否写库"的判据，与本节不同。
     */
    public boolean requiresApproval() {
        return requiresHitl();
    }

    public static ToolName fromApiName(String name) {
        return Arrays.stream(values())
                .filter(t -> t.apiName.equals(name))
                .findFirst()
                .orElse(null);
    }

    /** 意图到工具的反向映射：网关需要在不依赖模型发 function call 时自己派生工具。 */
    public static ToolName forIntent(Intent intent) {
        if (intent == null) {
            return null;
        }
        return Arrays.stream(values())
                .filter(t -> t.intent != null && t.intent == intent)
                .findFirst()
                .orElse(null);
    }
}

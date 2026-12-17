package com.shoppilot.tool.request;

import com.shoppilot.tool.schema.ToolParam;

/**
 * B23 aftercare 只读退款提案入参：只接受订单号。
 * 金额默认订单实付全额，不接受模型自填；租户/买家/操作人一律从已验签上下文取。
 */
public record ProposeRefundRequest(
        @ToolParam(description = "平台订单号，必须来自买家对话，不能猜测或编造") String orderNo) {
}

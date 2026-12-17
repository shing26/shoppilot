package com.shoppilot.tool.request;

import com.shoppilot.tool.schema.ToolParam;

/** B23 aftercare 只读资格判断入参：只接受订单号，不接受租户/买家/操作人覆盖。 */
public record CheckRefundEligibilityRequest(
        @ToolParam(description = "平台订单号，必须来自买家对话，不能猜测或编造") String orderNo) {
}

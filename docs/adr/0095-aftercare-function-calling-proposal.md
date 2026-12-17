# ADR 0095：Aftercare Function Calling 闭环——只读退款资格判断与提案

Date: 2026-12-17　Status: **Accepted**（所有者 2026-12-17 书面裁决，item 224 事件 e3677；按 ADR 0033 / 0092 / 0094 先例的所有者政策覆盖 v1.0.0 冻结）

Owner basis: 所有者书面裁决 D23-1=A、D23-2=A、D23-3=A、D23-4=A、D23-5=A（全取推荐）。**不改** ADR 0001–0094 的结论原文；本 ADR 只新增，记录政策依据、新端点/新只读工具边界与不变量。

Contract: [plans/b23-shoppilot-aftercare-function-calling.md](../../plans/b23-shoppilot-aftercare-function-calling.md)（v1.0 冻结）。
Ticket: [251-b23-sp-aftercare-function-calling](../../.scratch/shoppilot-mvp/issues/251-b23-sp-aftercare-function-calling.md)。
Related: [ADR 0028](0028-rest-error-envelope-covers-gateway-generated-errors-only.md)（错误信封）、[ADR 0033](0033-round17-reopen-for-architecture-completeness.md)（冻结期政策覆盖先例）、[ADR 0047](0047-refund-review-is-a-state-transition-gate.md)（现有退款审核闸门）、[ADR 0091](0091-internal-trial-hardening-program.md)（退款审批与回填边界）。

## Context

现有买家聊天链路里，退款意图 `ACTION_REFUND` 仍以 `applyRefund` 受理 + 人工 HITL 为终点；`applyRefund` 是 `MONEY_WRITE` 工具，会写入 `refunds`、订单 `REFUNDING` 与 `refund_work_item_outbox`。仓库已有跨模块工具契约、`ToolDispatcher`、`BizMockClient`、`LlmGateway` 与买家/调试台时间线，但缺少一条只读、可审计、可回归的售后 Function Calling 业务链：先查订单，再判断退款资格，最后生成结构化退款提案，且不自动发起退款。

现有退款资格规则分散在 `BizMockService.applyRefund` 内（状态可退、`createdAt` 起 7 天窗口、金额校验、在办退款唯一性），如果新链路另写一套，会出现“资格说可退、受理却拒绝”或两处窗口锚点不一致的风险。新链路还需要独立鉴权入口与工具面，避免改变既有 chat 的提示词、工具描述与 `actionDescriptors()` 四工具面。

## Decision

1. **D23-1 — 独立认证 HTTP 端点**：新增 `POST /api/v1/support/aftercare/refund-proposals`，走既有 Bearer `AuthFilter` 与 `TenantContext`，要求令牌包含买家 `customerId`（缺 `customerId` 的坐席/整店令牌拒绝，不继承整店回退）。客户端在 body/query/header 自报 `tenantId`/`customerId`/操作人一律忽略；请求体只有买家问题 `query`。不扩展现有 chat/SSE 入口，不改既有 prompt、工具面与写意图。
2. **D23-2 — 真实模型生产路径 + 0-token 测试**：生产路径复用既有 `LlmGateway` 与 `ToolDispatcher`，模型按只读工具 schema 逐步发起工具调用；CI/JVM 使用 0-token 桩与既有 replay 体系，不把 `MockLlmClient`/`DemoLlmClient` 冒充真实模型证据。本批未新增活体真实模型证据，活体运行须另记 profile/model。
3. **D23-3 — 完整三段只读链**：新增 `checkRefundEligibility`、`proposeRefund` 两个 `READ_ONLY` 工具（`requiresHitl=false`、`requiresApproval=false`），链路固定 `queryOrderDetail → checkRefundEligibility → proposeRefund`；资格与提案共用纯函数 `RefundEligibilityPolicy`，`applyRefund` 也改为调用同一规则，行为与既有错误语义保持。提案链路不调用 `applyRefund`、不创建 `Refund`/工单/outbox、不改变订单状态；`proposeRefund` 只在 `eligible=true` 时返回提案，提案固定 `requiresHumanApproval=true` 并声明人工审核/支付渠道到账边界。退款窗口锚点显式保持 `createdAt`（与现行 `applyRefund` 的 `Duration.between(createdAt, now) > 7d` 一致），不改为 `paidAt`；`paidAt` 缺失对可退状态 fail-closed。在办退款判定以 `refunds.active_order_id` 唯一约束为准（`activeRefundCount`），`existingRefundStatus` 仅作信息返回，不把历史/直插行的状态字段单独当作在办退款。
4. **D23-4 — 复用既有时间线，不新建页面**：本批只交付后端结构化响应（`steps[]`、`toolResults[]`、`proposal`/`reasons`/`degraded` 等）；展示面沿用既有 buyer/console 时间线口吻与形状，不改前端源码/产物、不新增静态入口或页面。工具面通过 `ToolName` 的 `intent=null` 与 `ToolContracts.aftercareDescriptors()` 隔离，既有 chat `actionDescriptors()` 四工具不变。
5. **D23-5 — moa README 另开票**：不在本批顺手修改 moa README 的两处过期陈述，也不做票外重构。

### 补充边界（实现口径）

- **工具调用真实性**：`steps[]`/`toolResults[]` 每一步都来自真实 `ToolDispatcher.dispatch` 与 biz-mock 工具状态；模型未发工具调用、未知工具、越序调用、编造订单号、工具失败或降级时，不合成成功结果或提案，返回结构化 `outcome`/`degraded` 或既有错误信封；多 tool call 只执行第一个并记录 `ignoredToolCalls`，复用既有 `shoppilot_llm_multi_tool_calls_total` 指标名（未新增指标名）。
- **脱敏**：资格/提案视图不包含原始手机号、详细地址、`tenantId`/`customerId`、内部 token/密钥；网关在把工具响应回给模型和写入响应 `toolResults` 前递归剔除敏感键；买家可见文案不暴露工具名、参数名或内部状态码。跨租户/跨买家与不存在订单同为 `NOT_FOUND`。
- **降级与异常**：biz-mock 超时/不可用/熔断返回结构化 `degraded=true`（不写成“无资格/可退款”）；LLM 超时/不可用返回 503 `downstream_unreachable` 错误信封；模型输出非法 JSON 或缺失提案字段 fail-closed 为 `INCOMPLETE`，不静默成功。
- **零 schema/依赖变更**：不新增 Flyway 迁移、表、列、生产依赖或新指标名。

## Considered Options

- **D23-1**：扩展现有 chat/SSE 入口（B）：否决。需要扩 `Intent`、`actionDescriptors()`、`PlanExecuteHandler`、prompt、cassette 与答案评测面，回归面大且会改变既有 chat 工具面。
- **D23-2**：全流程零网络 mock（B）：否决。生产路径应与真实模型/工具调用框架一致，只在 CI/JVM 用 0-token 桩/replay；同时明确区分两者证据。
- **D23-3**：只做查询+资格（B）或自动 `applyRefund`（C）：否决。B 不能形成完整只读提案闭环；C 突破“不自动动资金”的既有 HITL 边界。
- **D23-4**：新增 `/aftercare/` 独立页面（B）：否决。本轮复用既有时间线形状即可，避免新增静态入口、鉴权放行面与前端构建产物。
- **D23-5**：顺手修 moa README（B）：否决。属于独立文档问题，避免混入本批代码/测试证据。

## Consequences

- 买家或上层调用方可经独立认证端点获得可审计的三步只读退款提案；所有资金动作仍停在人工审核，`applyRefund` 的 `MONEY_WRITE`/HITL 分类不变。
- `checkRefundEligibility`、`proposeRefund` 与 `applyRefund` 共用同一资格规则，窗口锚点固定为 `createdAt`；异常数据（缺时间、未知状态、重复在办退款）fail-closed。
- 既有 chat 的 `actionDescriptors()` 仍为四个工具；新工具仅在 aftercare 端点暴露，`AnswerEgressGuard` 自动扫描到新工具名/字段。
- 本批只读提案链路无前端展示页改动；活体真实模型证据未在本批执行，后续如需活体须另记 profile/model 并与 0-token 测试分列。
- 既有 ADR 0001–0094、`CONTEXT.md`、历史证据目录与 gate 脚本判据均未改动。

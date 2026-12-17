# 251 — B23-SP：Aftercare Function Calling 闭环（查询订单 → 退款资格 → 只读提案）

Status: **implemented（2026-12-17；本地验证全绿；未 commit / 未开 PR；独立 Verifier 待复核）**

Contract: [`plans/b23-shoppilot-aftercare-function-calling.md`](../../../plans/b23-shoppilot-aftercare-function-calling.md)（v1.0 冻结；owner 2026-12-17 裁决 D23-1~D23-5 全取推荐 A/A/A/A/A，item 224 事件 e3677）
ADR: [`0095`](../../../docs/adr/0095-aftercare-function-calling-proposal.md)（新增；不改既有 ADR 0001–0094）

## What to build

在**不改变既有买家退款语义**（`ACTION_REFUND` 仍以 `applyRefund` 受理 + 人工 HITL 为终点）的前提下，补一条可审计、可回归的只读 Function Calling 业务链：

- **工具契约**：`ToolName` 新增 `checkRefundEligibility`、`proposeRefund`（`READ_ONLY`、`requiresHitl=false`、`requiresApproval=false`、`intent=null`）；`ToolContracts` 登记请求类型与 `aftercareDescriptors()` 三工具，保持 chat `actionDescriptors()` 四工具不变；新增 `CheckRefundEligibilityRequest`、`ProposeRefundRequest`、`RefundEligibilityView`、`RefundProposalView`（不含原始手机号/详细地址/`tenantId`/`customerId`）。
- **共享资格规则**：新增纯函数 `RefundEligibilityPolicy`（`PAID/SHIPPED/DELIVERED` 且 `createdAt` 起 7 天窗口内可退；`CREATED/COMPLETED/CANCELLED/REFUNDING/REFUNDED` 及异常数据 fail-closed；在办退款以 `active_order_id` 为准）；biz-mock 新增只读 `checkRefundEligibility`/`proposeRefund` 端点，`applyRefund` 改为调用同一规则但行为不变。
- **独立认证端点**：新增 `POST /api/v1/support/aftercare/refund-proposals`（走既有 Bearer `AuthFilter`，缺 `customerId` 拒绝），复用 `ToolDispatcher`/`LlmGateway`，执行真实三段链并返回结构化 `steps[]`、`toolResults[]`、`proposal`/`reasons`/`degraded`；不调用 `applyRefund`、不创建 `Refund`/工单/outbox、不改订单状态。
- **脱敏与降级**：工具响应在回给模型与返回响应前剔除敏感字段；biz-mock 超时/不可用/熔断结构化降级，LLM 失败返回 ADR 0028 错误信封；未知/越序/多 tool call/编造订单号按既有兜底，不伪造成功。
- **文档**：新增 ADR 0095、本票，追加 tracker、`docs/CODE_MAP.md`、`docs/EVIDENCE.md`；同步 `README.md`/`docs/STATUS.md`/`docs/TUNING_PLAN.md` 数字锚点。

## Blocked by

- none。owner 2026-12-17 已书面裁决 D23-1~D23-5 全取推荐，契约 v1.0 已冻结；基线 `origin/main` = `d5cddcbb48ec26b325aa416d9dfc3171a82a82b1`。

## Verify

按 [`plans/b23-shoppilot-aftercare-function-calling.md`](../../../plans/b23-shoppilot-aftercare-function-calling.md) §5 执行，读数与证据边界见 `docs/EVIDENCE.md` 的 B23-SP 条目：

- `git rev-parse HEAD`、`git status --short`、`git diff --check`
- `.\mvnw.cmd -B -ntp verify`（Linux/CI 等价 `bash ./mvnw -B -ntp verify`）
- 定向：`AftercareToolSchemaTest`、`RefundEligibilityTest`、`RefundProposalToolTest`、`AftercareProposalFlowTest`、`AftercareProposalControllerTest`
- `python scripts/gen_status.py --check`、`verify_doc_truth.py`、`check_coverage.py`、`verify_llm_replay.py`、`verify_answer_eval.py` 及契约 §5 其余 0-token 门禁
- 本批未改前端源码/产物与 `scripts/*.ps1`，故不跑前端三件套与 PS 语法门（如实登记）

## 验收项

AC1 基线与范围（改动全部落在 §3 Allowed paths，历史证据未移动，无秘密/日志入库）；
AC2 两个只读工具契约、schema、既有契约测试不变、`AnswerEgressGuard` 自动纳入、label 可读；
AC3 查询步真实经 `ToolDispatcher → BizMockClient → biz-mock`，缺/编造订单号不查询，跨店/跨买家同为 `NOT_FOUND`；
AC4 固定 Clock 资格矩阵（状态、7 天边界、金额、异常 fail-closed、在办退款）与 `applyRefund` 锚点一致；
AC5 仅 `eligible=true` 生成提案，提案 `requiresHumanApproval=true` 与边界声明，全程无写；
AC6 工具调用链不伪造，未知/越序/多 tool call/降级有确定性结果；
AC7 新端点鉴权、缺 `customerId` 拒绝、客户端身份覆盖无效、biz-mock 内部端点 401；
AC8 视图/响应/工具消息/日志无原始 PII、`tenantId`/`customerId`、内部凭证，买家可见文本不泄露工具/参数/内部状态码；
AC9 下游超时/不可用/熔断、LLM 失败、非法 JSON/多 tool call 确定性处理，无静默成功；
AC10 全量 JVM 四模块 0 failures/0 errors/0 skipped，0-token 与文档门禁全绿，既有断言/阈值/gold 未改；
AC11 证据绑定 HEAD SHA + `git status --short`，命令与退出码、测试/覆盖读数入 `docs/EVIDENCE.md`，独立 Verifier 重跑；
AC12（条件）展示面沿用既有时间线形状，不改前端与既有 UI 断言。

## Handoff notes

- **关键决策**：D23-1=A 独立认证端点 `POST /api/v1/support/aftercare/refund-proposals`（Bearer + 必须 `customerId`）；D23-2=A 生产走既有 `LlmGateway` 真实模型，CI/JVM 0-token 桩/replay，活体证据另记；D23-3=A 完整只读三段链，资格/提案/`applyRefund` 共用 `RefundEligibilityPolicy`，窗口锚点显式保持 `createdAt`（与现行 `applyRefund` 一致），在办退款以 `active_order_id` 为准；D23-4=A 复用既有时间线口吻，仅后端结构化响应，不改前端/不新建页面；D23-5=A moa README 另开票。新工具以 `intent=null` + `aftercareDescriptors()` 与 chat 四工具面隔离。
- **实现落点**：`ToolName`/`ToolContracts` 与新 request/view；`RefundEligibilityPolicy`、`BizMockService`（新增只读方法 + `applyRefund` 共用规则与同 token 并发重放优先）、`ToolController`；`ToolDispatcher` label 分支、`aftercare/AftercareProposalService`（有界循环、工具白名单、参数只保留 `orderNo`、响应递归脱敏、降级/失败/多调用结构化）、`web/AftercareProposalController`。
- **验证落点**：见 `docs/EVIDENCE.md` B23-SP 条目（绑定实现时 HEAD、`git status --short`、全量/定向/门禁命令与退出码、测试计数、覆盖率）。新增测试：`AftercareToolSchemaTest`、`RefundEligibilityTest`、`RefundProposalToolTest`、`AftercareProposalFlowTest`、`AftercareProposalControllerTest`；既有断言/阈值/gold/cassette/门禁脚本零改动。
- **边界（未做项照登）**：本批未跑活体真实模型/完整栈，0-token 测试不能冒充真实模型证据；未改前端与 `static/buyer|workspace`；未跑 PS 语法门（未改 `scripts/*.ps1`）；`applyRefund` 对历史直插、`active_order_id` 为空的退款行沿用既有行为（不把孤立状态字段当作在办退款）；未改 moa README 与 PG 复核（另票）；实现工作树预存的 `mvnw.cmd`/`.mvn/wrapper/maven-wrapper.properties` CRLF/LF 差异不属于本批，未触碰、未提交。
- **三个现场追问**：① 后续是否需要为 `/api/v1/support/aftercare/refund-proposals` 补一条真实模型活体脚本与 profile/model 记录（并在 `eval/results/` 归档汇总），把 0-token 与活体证据分列？② 买家端是否要把新端点的 `steps[]`/`proposal` 接入既有时间线展示（需要新票明确 UI 契约与前端构建产物）？③ 历史/直插、`active_order_id` 为空的退款行是否需要在数据层补齐或迁移巡检，以避免“状态字段显示退款中但未被在办唯一约束覆盖”的歧义？

# B23-SP 契约草案：Aftercare Function Calling 闭环（查询订单 → 退款资格 → 提案）

> **状态：冻结 v1.0（2026-12-17）。** Owner 书面裁决「全取推荐」（item 224 事件 e3677），D23-1~D23-5 全部 A。冻结口径：①独立认证 HTTP 端点 `POST /api/v1/support/aftercare/refund-proposals`；②生产走既有 `LlmGateway` 真实模型、CI/JVM 用 0 token 桩/replay，活体另记 profile/model；③完整三段链 `queryOrderDetail → checkRefundEligibility → proposeRefund`，全程只读、不自动 `applyRefund`；④复用既有 buyer/console 时间线口吻，不新建页面；⑤moa README 两处过期陈述另开票，本批不碰。Implementer 不得改本契约；§3/§4/§5 中的候选以本裁决收敛。
> **基线：** 勘察基线 `HEAD = 0bd08cee437bec3decf8a9bfd55ab5fab593df02`（本冻结文件形成时）。**实现必须在 rebase 到远端 `main = d5cddcbb48ec26b325aa416d9dfc3171a82a82b1` 后重新取 HEAD SHA 并写入证据。** 协调方已用 `git -c http.proxy= -c https.proxy= -c http.https://github.com.proxy= fetch origin main` 成功把本地 origin/main 更新到 `d5cddcb`。
> **基线漂移：** `gh api compare 0bd08ce...d5cddcb` = ahead_by 5（B19 issue #28），涉及 `README.md`、`docs/STATUS.md`、`docs/TUNING_PLAN.md`、`docs/CODE_MAP.md`、`docs/EVIDENCE.md`、ADR 0092、两份 plan、tracker 与 `KnowledgeRevision*`/`Ingest*`/`KnowledgePublish*`；**未触及**本批 `agent`/`ToolName`/`ToolContracts`/`BizMockService` 订单退款路径。README/STATUS 数字门禁已随 B19 更新，实现轮必须按新基线跑 `gen_status.py --check`/`verify_doc_truth.py`，只同步数字/状态，不改判据。
> **环境事实：** 本 worker 启动时 setup hook 报告失败，但 shell、文件读取、`git`、`gh`、`Write` 均可正常工作；不影响本草案，已按只读约束写出且只新增本文件。
> **证据边界：** 本文所有现状均按上述 HEAD 实测到 `file:line`；**未在只读勘察中启动 infra、未重跑构建/测试、未采信 `docs/EVIDENCE.md`、`docs/acceptance/**` 或 `docs/STATUS.md` 的自评数字**。`docs/STATUS.md:8` 的 `1103 tests / 191 suites` 只是仓内声明，实现/Verifier 必须重跑并在证据中绑定实际 HEAD。

---

## 0. 一句话

在 **不改动既有买家退款语义**（`ACTION_REFUND` 仍以 `applyRefund` 受理 + 人工 HITL 为终点）的前提下，补一条可审计、可回归的 Function Calling 业务链：**查订单 → 判断退款资格 → 生成结构化退款提案**；不自动放款、不伪造工具结果、不新增“提案已提交”类资金承诺。

---

## 1. 现状（全部实测）

### 1.1 入口、Agent 编排与现有 Function Calling 框架

| 事实 | 锚点 |
| --- | --- |
| 同步入口 `POST /api/v1/support/chat`；SSE 入口 `POST /api/v1/support/chat/stream`；共用 `AgentStateMachine.run` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatController.java:48,88,146-148`；`agent/AgentStateMachine.java:65-67` |
| 有界状态机 10 状态：`INTAKE→TRIAGE→CACHE_READ→RETRIEVE→PLAN→TOOL_EXEC→SLOT_ASK→REPLY→CACHE_WRITE→FALLBACK` | `agent/AgentState.java:8-18` |
| 模型面在 `TurnOrchestrator` → `RetrieveHandler` → `PlanExecuteHandler` → `ComposeHandler` → `PersistHandler`；`PlanExecuteHandler.execute` 每轮调用 `llm.complete` 并把 `ToolContracts` 工具面交给模型 | `agent/TurnOrchestrator.java:444-478`；`agent/PlanExecuteHandler.java:69,107-112,463-465` |
| 工具轮硬上限 4（`max-tool-rounds`，全档统一；默认值 `SHOPPILOT_AGENT_MAX_TOOL_ROUNDS:4`） | `shoppilot-gateway/src/main/resources/application.yml:153-157`；`PlanExecuteHandler.java:107,265` |
| 工具契约枚举：**当前仅 4 个工具** `queryOrderDetail` / `queryLogistics` / `modifyDeliveryAddress` / `applyRefund`，含 `Intent`、`ToolRiskTier`、`requiresHitl/requiresApproval` | `shoppilot-tool-api/src/main/java/com/shoppilot/tool/ToolName.java:5-10,33-56` |
| 工具入参/出参与 Function Schema 同源：`ToolContracts.REQUEST_TYPES` 登记 4 个 `*Request`，`ToolSchemaGenerator` 从 record component 反射生成 OpenAI `tools` 描述符；`actionDescriptors()` 当前把 4 个动作工具一起下发 | `tool/ToolContracts.java:18-22,38-46`；`tool/schema/ToolSchemaGenerator.java:26-35,37-70` |
| 工具执行：`ToolDispatcher` 做未知工具拦截、缺槽追问、订单号格式+买家对话溯源（防编造/防撞库）、风险指标、写工具幂等/业务锁；`BizMockClient` 经 HTTP 带 `X-Internal-Token` / `X-Tenant-Id` / `X-Customer-Id` 调 biz-mock `/api/tools/{apiName}` | `agent/ToolDispatcher.java:91-130,216-227,275-310`；`agent/BizMockClient.java:58-106`；`agent/IdempotencyService.java:56-58` |
| biz-mock 仅四个工具端点 | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/ToolController.java:21-53` |
| `ToolName` 新增枚举会导致网关两个 `switch (tool)` 编译面变化（`ToolDispatcher.label` 无 `default`；`ReplayReply` 有 `default`），且 `AnswerEgressGuard` 会从 `ToolName.values()` + 请求字段动态扩建禁用标识符 | `agent/ToolDispatcher.java:302-310`；`agent/ReplayReply.java:31-49,65-75`；`agent/AnswerEgressGuard.java:70-97` |

**结论：** Aftercare 不是“没有 Function Calling”——工具契约、schema 反射、模型 tool loop、槽位追问、幂等、HITL、SSE `tool_executing`/`tool_result` 都已在仓内。缺的是**资格判断（只读规则工具）与结构化提案（只读输出）**，以及一个不被既有退款写意图语义绑死的编排入口。

### 1.2 订单 / 退款数据模型与现有资格规则

| 事实 | 锚点 |
| --- | --- |
| `Order`：`id`、`@TenantId tenantId`、`customerId`、`amountFen`、`status`、`categoryCode/categoryName`、`serviceFlags`、地址、`createdAt/paidAt/shippedAt/deliveredAt` | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/Order.java:26-89` |
| `Refund`：`orderId`、`customerId`、`amountFen`、`reason`、`status`、`ticketId`、`activeOrderId`；唯一约束 `(order_id,idempotency_token)` 与在办唯一键 | `bizmock/domain/Refund.java:18-64`；`docs/CODE_MAP.md:56` |
| `OrderStatus.refundable()`：仅 `PAID / SHIPPED / DELIVERED`；`addressModifiable()` 仅 `CREATED / PAID` | `shoppilot-tool-api/src/main/java/com/shoppilot/tool/view/OrderStatus.java:14-21` |
| 现有 `applyRefund` 资格闸：归属 `findOwned` → 已存在幂等重放 → `refundable()` → **7 天窗口以 `order.createdAt` 计算**（`REFUND_WINDOW = Duration.ofDays(7)`）→ 金额 `amount <= order.amountFen` → 事务内插 `Refund(PENDING_REVIEW)`、订单置 `REFUNDING`、写 outbox、事务外开工单；**不是只读判断，会真实冻结订单并进入人工审核** | `bizmock/service/BizMockService.java:56,281-351`（状态闸 `:297-301`；窗口 `:302-305`；金额 `:309-312`；事务 `:321-345`） |
| 归属：`@TenantId` 自动拼租户条件；`findOwned(orderNo)` 在 `customerId != null` 时加 `findByIdAndCustomerId`，**为 null 时回退整店可查（给坐席）**；买家入口 `buyerOwned` 缺 `customerId` 直接空 | `BizMockService.java:465-471,212-217`；`Order.java:30-36` |
| 退款回读：`OrderView` / `OrderDetailView` 带 `refundReview` 与 `payoutBoundary`；无退款为 null，受理后固定 `PAYMENT_CHANNEL`（到账由支付渠道处理） | `tool/view/OrderView.java:13-32`；`tool/view/OrderDetailView.java:19-49`；`BizMockService.java:111-133,483-498` |
| 买家端详情会把 `receiverPhone` 脱敏为 `138****5678`；**但工具路径 `toView` 仍把原始 `receiverPhone`/地址放进 `OrderView` 回执给模型** | `BizMockService.java:172-183,226-235`（脱敏）与 `:473-481`（工具回执未脱敏） |
| 独立 `kernel/`（commerce-contract/shopify）有 `RefundPolicy`（按 `paidAt` 算窗口）、`RefundQuoter`、`RefundWorkflow`（REQUESTED→APPROVED→SUBMITTED），**不进入根 reactor、不接网关/biz-mock** | `kernel/shoppilot-commerce-contract/src/main/java/com/shoppilot/commerce/RefundPolicy.java:26-31`；`RefundWorkflow.java:54-65`；`docs/CODE_MAP.md:14-24` |

**规则冲突（必须显式裁决，不得静默改）：** biz-mock 现用 `createdAt` 算 7 天，kernel 用 `paidAt`；`Order` 中两者可相差 600 秒（`SeedRunner.java:354-356`）。新资格工具必须与 `applyRefund` 同一事实源（建议抽 `RefundEligibilityPolicy` 纯函数供二者共用），否则会出现“资格说可退、applyRefund 说超窗”的分裂。

### 1.3 既有 AI 路径与新链路的三个冲突点

1. **Prompt 规则 9 要求退款直接调用 `applyRefund`，不要先查订单预判**（`prompts/agent-system/v1.2.0.md:15`），与“查询→资格→提案”三段链相冲突。
2. **`ACTION_REFUND` 的写意图守卫把 `APPLY_REFUND` 当唯一 expected write**：`PlanExecuteHandler.expectedWriteTool` 映射 `ACTION_REFUND -> APPLY_REFUND`（`PlanExecuteHandler.java:85,468-477`）；模型只给提案不调 `applyRefund` 会被 nudge，仍不调则可能触发 `TOOL_ROUNDS_EXHAUSTED` 降级/工单（`:119-142,272-278`）或 `WriteClaimGuard`（`agent/WriteClaimGuard.java:366` 注释明确只对 `applyRefund` 生效）。
3. **`ToolContracts.actionDescriptors()` 当前一次下发全部动作工具**（`ToolContracts.java:38-46`），`ToolSurfacePolicy` 对任一 action/UNKNOWN 意图都返回全量动作面（`orchestration/ToolSurfacePolicy.java:26-41`）。直接把资格/提案加进该枚举会扩大既有 chat 工具面，影响 prompt 行为、答案卡 fixture 与回放（见 §1.5）。

### 1.4 鉴权、多租户与脱敏边界

- 网关 `AuthFilter`：非静态路径一律 `Authorization: Bearer` 租户 JWT，身份只从 token 取，拒绝/忽略客户端自带 `tenantId`/`X-Tenant-Id`；平台前缀独立验平台令牌；`/api/v1/support/ops/**` 与 `/platform/**` 另有拦截器，**`support` 普通路径只需有效租户 JWT**（`identity/AuthFilter.java:55-102,112-118`；`config/WebMvcConfig.java:25-29`）。
- biz-mock `InternalAuthFilter`：除 actuator 外必须 `X-Internal-Token`；非平台路径必须有 `X-Tenant-Id`；身份从网关头取（`bizmock/web/InternalAuthFilter.java:32-63`）。
- 新链路若走 HTTP 端点，走既有 AuthFilter 即可；若在 biz-mock 加工具端点，必须走既有 `ToolController`/内部凭证+租户上下文，不新增匿名面。跨租户/跨买家一律 `NOT_FOUND`（`BizMockService.java:511-514`；`OrderQueryController.java:20-21`）。

### 1.5 CI 真值门禁与测试耦合（改代码前必须知道）

- `ci-subset.yml` 执行：`mvnw verify`（`:57-58`）、Eval judge/离线 rescore/套件/任务/检索/安全/LLM replay/答案 eval（`:64-135`）、`check_coverage.py` + `gen_status.py --check` + `verify_doc_truth.py` + env 渲染/compose config（`:144-150`）、前端 `npm ci/typecheck/build/test` 与产物 `git diff --exit-code` + 未跟踪断言（`:197-232`）。
- **README/STATUS/TUNING_PLAN 数字门禁**：`verify_doc_truth.py:68-130` 从 surefire 现算 tests/suites，校验 README JVM badge（`README.md:12`）、ADR badge（`:13`，当前 93 篇）、复现段“四模块 a + b + c + d = N 项”（`:688`）、CI 段“**N 条** JVM 测试”（`:405`）、`docs/TUNING_PLAN.md:19,203,294`、README 唯一 `shoppilot_*` 指标名计数（`README.md:504`，当前 83）；`STATUS.md:8` 只能由 `scripts/gen_status.py` 生成，不能手改。
- **“repo-map / openapi 快照”实测**：本仓**未发现**名为 repo-map 或 OpenAPI 快照的受检文件/脚本；`docs/CODE_MAP.md` 是说明文，不是快照校验；ADR 0002 提到 tool-api 负责 OpenAPI schema 契约，但当前唯一机器消费的工具描述符 fixture 是 `eval/answer-tool-descriptors.json`（4 工具旧描述符）与 `eval/llm-cassettes/**`。
- **会因新增工具/改 schema 受影响的门禁**：
  - `ToolSchemaGeneratorTest.java:20-33,50` 逐字断言地址字段集合、`required` 与 `10023`；`ToolContractApprovalTest.java:17-22` 逐工具断言审批标志；`ToolRiskTierTest.java:26-28` 遍历全部工具不得为 `IRREVERSIBLE_WRITE`。
  - `AgentRoleTest.java:38-42`、`HandoffGoldenSetTest.java:71-73,141-142` 用 `ToolContracts.actionDescriptors()` 动态比对工具面大小（加工具不一定红，但语义上扩大了 chat 面；不要改其期望来适配）。
  - `verify_llm_replay.py:38-44` 从 `ToolName.java` 正则解析已知工具名并校验 cassette toolCall 合法性；cassette 与基线逐字节比对。
  - `verify_answer_eval.py:63-70` 把 `eval/answer-tool-descriptors.json` 与 201 动作卡里的 `tools` 钉在一起；`promptCatalog` 当前 `v1.2.0`（`prompts/agent-system/meta.json`），改 prompt 文本或版本会使 60 条答案 cassette 全部哈希失配，必须重录（真实模型）。
  - 静态入口若新增，`StaticEntryExemptionTest.java:30-50` 与 `AuthFilter.shouldNotFilter` 需同步，且不能削弱既有断言。
- **可复用测试夹具**：`GatewayMainPathJvmTest.java:78-83` 用真实 `ChatController`/`AgentStateMachine`/`ToolDispatcher`，只 mock HTTP/检索/模型边界；`PlanExecutionTest.java` 用 mock `LlmGateway`/`BizMockClient` 测计划链；`LlmCassetteRecorder.java:60-108` + `ReplayLlmClient` 是真实模型录放夹具；`MockLlmClient`/`DemoLlmClient` 是确定性桩（`llm/DemoLlmClient.java` 明确“仍是模板，不是真模型”）；seed 固定单 `90001-90004`(T001)、`91001/91002`(T002)（`SeedRunner.java:318-365`，时间相对 `now`，单测应注入 `Clock` 而非依赖 wall clock）。

### 1.6 其他被点名事项

- **PG profile 空参数复核**：仓内登记是 `PlatformAuditEventRowRepository.search` 的 `(:param is null or ...)` 在 PostgreSQL 方言下类型推断未在完整 PG 栈复现（`docs/EVIDENCE.md:1277,1313`）。当前订单/退款查询全为派生查询与固定谓词，**与 B23 无直接关系**；新资格查询若使用可空 JPQL 参数需改用固定分支/显式类型，否则会新增同类风险。不要顺手夹带该复核。
- **B22 Warden**：本仓未发现 Warden/B22 源码或文档；只能借鉴“过程时间线”的产品口吻，不引入其组件/依赖，不照搬页面。
- **moa README**：本工作区无 moa 仓库文件，属于跨仓事项，见 D23-5。

---

## 2. 交付物候选（落点、新增 vs 复用）

| 环节 | 复用（不改语义） | 新增候选 | 说明 |
| --- | --- | --- | --- |
| ① 查询订单 | `ToolName.QUERY_ORDER_DETAIL`、`QueryOrderDetailRequest`、`ToolContracts`、`ToolDispatcher` 槽位/溯源、`BizMockClient` HTTP、`BizMockService.queryOrderDetail`（`BizMockService.java:101-109`）、`ToolController.queryOrderDetail`（`ToolController.java:32-35`） | 无需新工具；仅补新链路的调用/测试夹具 | 订单号缺失/未在买家对话出现 → 沿用 `slotAsk`/编造拦截，不发起查询（`ToolDispatcher.java:109-115,216-227`） |
| ② 判断退款资格 | 规则来源：`OrderStatus.refundable()`、`REFUND_WINDOW`、`amount <= order.amountFen`、在办退款唯一键（`BizMockService.java:297-312`；`Refund.java:59-64`）；语义参考 kernel `RefundPolicy`（不接 kernel） | 新 `ToolName`（建议 `checkRefundEligibility`，`READ_ONLY`）；新 `CheckRefundEligibilityRequest(orderNo)`；新 `RefundEligibilityView`（`eligible`、`reasons[]`、`ruleVersion/ruleIds`、`orderStatus`、`evaluatedAt`、`deadline`、`maxRefundableFen`、`existingRefundStatus`）；新纯函数 `RefundEligibilityPolicy`（biz-mock，供资格工具与 `applyRefund` 共用）；`ToolController` 新端点 + `BizMockService` 新只读方法 | 永远只读、不建 `Refund`、不改订单状态；仅输出脱敏/无 PII 字段；跨租户/跨买家同 `NOT_FOUND`。**必须与 `applyRefund` 共用同一规则实现**，并处理 `createdAt`/`paidAt` 锚点分歧 |
| ③ 出提案 | 复用 `ToolContracts`/`ToolSchemaGenerator`/`ToolDispatcher`/`BizMockClient` 管道；复用 SSE `plan`/`tool_executing`/`tool_result` 事件结构与 `AgentRunRecorder` 白名单快照（`EventSink.java:8-72`；`agentrun/AgentRunRecorder.java:25-31,94-154`） | 候选 A（推荐）：新只读工具 `proposeRefund`（或 `createRefundProposal`），入参 `ProposeRefundRequest(orderNo)`，返回 `RefundProposalView`（`eligible`、`amountFen`、`reason`、`requiresHumanApproval=true`、`nextAction`、`policyVersion`、`disclaimer`）；不落库、不调 `applyRefund`。候选 B：不新增提案工具，模型据前两步结果在回答文本里给提案（难做结构断言）；候选 C：提案落库/出 outbox（需迁移与状态机，不建议首轮） | 提案是**只读建议**；真正退款仍由既有 `applyRefund` 受理 + 人工审核（`BizMockService.java:280-351`；ADR 0047 决策三/六）。提案金额默认订单实付全额，不接受模型自填金额（或仅允许 0<amount<=order.amountFen 并严格校验） |
| 编排入口 | `LlmGateway`（既有 dev/local/perf/demo/replay 五态，`LlmGateway.java:41-69`）；`ToolDispatcher`；`ToolContracts`/schema；`IdempotencyService`（读工具不写）；错误信封 `ApiErrorWriter`/ADR 0028 | 候选见 D23-1：独立 `POST /api/v1/support/aftercare/refund-proposals`（新 controller + 编排 service，返回 `steps[]`、`toolResults`、`proposal`）；不新增数据库迁移 | 推荐独立端点：绕开 `ACTION_REFUND` 的 `expectedWrite=APPLY_REFUND` 与 prompt 规则 9，不扰动既有 chat/gold/cassette；若选 chat 扩展，需显式改 `expectedWrite`/prompt/工具面并承担回归面 |
| 产品展示面 | 现有 `/buyer/` `ChatThread.vue:199` Agent Run 折叠时间线、`/console.html` 状态机时间线、`AgentRun` 白名单字段 | 候选见 D23-4：默认只复用既有时间线口吻与 `steps`/`plan` 结构；若 owner 选独立页，则新增无构建 `/aftercare/` 静态页（时间线 + 提案卡 + 失败/越权态） | 不照搬 Warden；不改既有静态入口放行断言以外的入口行为 |

---

## 3. 窄 Allowed paths 候选（精确到文件；实现轮只允许改这些）

### 3.1 必须（按推荐 A：独立端点 + 只读工具 + 零新 Intent/零新表）

- 契约/tracker/文档：`plans/b23-shoppilot-aftercare-function-calling.md`（本文件）；`docs/adr/0095-aftercare-function-calling-proposal.md`（**新增**；按冻结期先例记录 owner 政策覆盖与“新增只读工具/端点”决策，不改既有 ADR，编号以冻结时空闲为准）；`.scratch/shoppilot-mvp/issues/251-b23-sp-aftercare-function-calling.md`（**新增**，编号以 rebase 后空闲为准）；`.scratch/shoppilot-mvp/README.md`；`docs/CODE_MAP.md`；`docs/EVIDENCE.md`（只追加本轮证据行）。
- **预先纳入的 CI 真值门禁文件（只允许数字/状态同步，禁改判据/阈值）**：`README.md`（JVM Tests/ADR badge、四模块数字、CI 测试数、唯一指标名计数——未增指标名通常只改 tests/ADRs）；`docs/STATUS.md`（仅由 `python scripts/gen_status.py` 生成，不手改）；`docs/TUNING_PLAN.md`（JVM tests/suites 与“全绿”锚点）。
- `shoppilot-tool-api`：`src/main/java/com/shoppilot/tool/ToolName.java`（新增只读工具，`requiresApproval/requiresHitl` 默认 false）；`.../ToolContracts.java`（登记新请求；保持 chat 的 `actionDescriptors()` 四工具不变，新增 aftercare descriptors 供新端点使用——若 D23-1-B 再改）；新增 `.../request/CheckRefundEligibilityRequest.java`、`.../request/ProposeRefundRequest.java`、`.../view/RefundEligibilityView.java`、`.../view/RefundProposalView.java`。
- `shoppilot-biz-mock`：新增 `src/main/java/com/shoppilot/bizmock/service/RefundEligibilityPolicy.java`（纯函数规则）；`.../service/BizMockService.java`（新只读方法；`applyRefund` 仅改为调用共享规则，行为不变）；`.../web/ToolController.java`（新工具端点）。
- `shoppilot-gateway`：`src/main/java/com/shoppilot/gateway/agent/ToolDispatcher.java`（`label` 新分支、缺槽文案；溯源/幂等/风险沿用）；新增 `.../gateway/aftercare/AftercareProposalService.java`（有界模型/工具循环或确定性编排）；新增 `.../gateway/web/AftercareProposalController.java`（`POST /api/v1/support/aftercare/refund-proposals`，走既有 Bearer AuthFilter，缺 customerId 拒绝）。
- 新增测试（不改既有断言）：`shoppilot-tool-api/src/test/java/com/shoppilot/tool/schema/AftercareToolSchemaTest.java`、`shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundEligibilityTest.java`、`.../RefundProposalToolTest.java`、`shoppilot-gateway/src/test/java/com/shoppilot/gateway/aftercare/AftercareProposalFlowTest.java`、`.../gateway/web/AftercareProposalControllerTest.java`。
- 若启用展示面（D23-4-A 复用 buyer 时间线时）：`frontend-buyer/src/components/ChatThread.vue`、`frontend-buyer/src/api.ts`、`frontend-buyer/src/types.ts`、对应新增 `frontend-buyer/src/*.test.ts`，以及构建产物 `shoppilot-gateway/src/main/resources/static/buyer/**`（必须与源码同 commit；`workspace` 仅在源码变动时重建）。

### 3.2 可选——仅当 owner 选对应 B 项

- **仅当 D23-1=B（扩展现有 chat/SSE）**：`shoppilot-tool-api/.../Intent.java`、`shoppilot-tool-api/.../ToolContracts.java`（actionDescriptors 扩面）、`shoppilot-gateway/.../PlanExecuteHandler.java`、`TurnOrchestrator.java`、`governance`/`ToolSurfacePolicy.java`、`prompts/agent-system/**`、`eval/answer-tool-descriptors.json`、`eval/llm-cassettes/**`、`eval/answer-cassettes/**`；**需同时承担重录真实模型 cassette 与既有答案/回放门禁更新**。
- **仅当 D23-4=B（新增 `/aftercare/` 静态展示页）**：`shoppilot-gateway/src/main/resources/static/aftercare/**`（新，无构建）、`shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AuthFilter.java`、`shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/StaticEntryExemptionTest.java`（仅新增入口断言，不改既有）、`scripts/verify-aftercare-ui.mjs`（活体冒烟，可选）。
- **仅当 D23-3=C（自动发起 applyRefund）**：不接受；若 owner 坚持，须另开 ADR/新端点/审批闸门重设计，不在本 Allowed paths 内。
- **仅当 D23-2 要真实模型活体证据**：`scripts/verify-aftercare-function-calling.ps1`（新）、`eval/results/<timestamp>/`（证据目录，仅汇总产物入库）；不写 `.env`/密钥。

### 3.3 明确不允许（即使看起来相关）

- 不改 `docs/adr/0001-0094*` 既有原文、`CONTEXT.md`、`.scratch/shoppilot-mvp/issues/` 历史票、历史证据目录、`eval/cases-part*.jsonl`、`eval/handoff-golden.jsonl` 与任何 gate 脚本的判据/阈值。
- 不改 `shoppilot-gateway/.../application.yml` 的默认模型/profile（除非 owner 单独裁决）；不碰 `mvnw`/`mvnw.cmd`；不新增生产依赖；不新增 Flyway 迁移（推荐方案无 schema 变更）。

---

## 4. Acceptance criteria 候选（可执行/可核查）

- **AC1 基线与范围**：`git rev-parse HEAD` 与 `git status --short` 入证据；改动文件全部落在 §3 Allowed paths；`git diff --check` 为空；历史证据目录未移动/删除；无秘密/日志入库。
- **AC2 工具契约与 schema**：新增两个只读工具（`checkRefundEligibility`、`proposeRefund`）在 `ToolName` 中 `riskTier=READ_ONLY`、`requiresHitl=false`、`requiresApproval=false`；`ToolContracts` 能生成 schema（参数名来自 record component）；`ToolSchemaGeneratorTest`/`ToolContractApprovalTest`/`ToolRiskTierTest` 既有用例不改且通过；`AnswerEgressGuard` 扫描清单自动包含新工具名/字段；`ToolDispatcher.label` 新分支可读且不含内部字段名/参数表。
- **AC3 查询步真实性**：给定买家说过的订单号，链路实际经 `ToolDispatcher` → `BizMockClient` HTTP → biz-mock `queryOrderDetail`（测试中用真实 `ToolDispatcher` + 真实 biz-mock service 或明确记录的 HTTP 桩，不伪造结果）；订单号缺失/未在买家对话出现时走 `slotAsk`/拒绝且 **不发起查询**（`ToolDispatcherOrderNoProvenanceTest` 语义保持）；跨店/跨买家返回 `NOT_FOUND`，响应/日志不出现订单归属字段或别店字段。
- **AC4 资格判断正确性（固定 `Clock` 边界矩阵）**：
  - `PAID / SHIPPED / DELIVERED` 且窗口内 → `eligible=true`；
  - `CREATED / COMPLETED / CANCELLED / REFUNDING / REFUNDED` → `eligible=false` 且给出区分原因（含“已存在在办退款/订单退款中”）；
  - 窗口边界：恰好 7 天仍可退、`7天+1秒` 拒绝（与现行 `applyRefund` 规则 `Duration > 7d` 一致）；窗口锚点必须与 `applyRefund` 同源，若改为 `paidAt` 须显式 ADR 决策且 `applyRefund` 同步，不允许两处不一致；
  - 金额：`amountFen<=0`、`amountFen>order.amountFen` 拒绝（若提案参数允许金额），默认提案为订单实付全额；`amountFen` 不得被模型伪造为超限值；
  - 缺 `createdAt/paidAt`、未知状态、重复在办退款等异常数据 fail-closed，返回明确原因，不 500/NPE。
- **AC5 提案生成与只读性**：`eligible=true` 才生成 `RefundProposalView`；`eligible=false` 只返回拒绝原因，不返回金额/提案；提案固定 `requiresHumanApproval=true`，并明确“人工审核/到账由支付渠道处理”的边界；**提案链路不调用 `applyRefund`、不创建 `Refund` 行、不改变订单状态、不创建工单/outbox**（测试断言 DB 侧无写、无 `applyRefund` 调用）；`proposeRefund` 的输入不接受租户/买家/操作人覆盖。
- **AC6 工具调用链不伪造**：成功响应的 `steps`/`toolResults` 每一步都对应真实 `dispatch` 与工具状态；模型若未发工具调用或工具失败，不得合成 `tool_result=OK` 或伪造提案；若模型返回未知工具/编造参数，走既有兜底（`ToolDispatcher` unknown/fabricated）且不落假结果；降级（`TIMEOUT`/`UNAVAILABLE`/熔断）必须返回结构化降级（明确 `degraded=true` 或 ADR 0028 错误信封/5xx），不得把不可用写成“无资格/可退款”。
- **AC7 鉴权与多租户**：新端点无 Bearer → 401；T002/C200 查询 T001/90001 → 与不存在同形（`NOT_FOUND`/404 且无 PII/归属泄露）；客户端在 body/query/header 自报 `tenantId/customerId` 不生效；缺 `customerId` 的 token 被拒绝（不继承坐席整店回退）；biz-mock 新工具端点缺/错 `X-Internal-Token` → 401，缺租户头 → 401。
- **AC8 数据脱敏与出站**：新资格/提案视图、响应 `steps`、trace、AgentRun 快照、日志中**不得出现**原始手机号、详细地址、`tenantId/customerId`、内部 token/密钥；若答案回给买家包含地址相关字段，必须已是 `maskPhone` 形态；`AgentRunRecorder` 白名单原则不被绕过；买家可见文本过 `AnswerEgressGuard`，不暴露工具名/参数名/内部状态码。
- **AC9 失败与降级**：biz-mock 超时/宕机/熔断、LLM 超时/不可用、模型输出非法 JSON/多 tool call 均有确定性行为（可断言的状态或错误信封）；无“静默成功”；无第二跳伪造；失败不写业务状态；多 tool call 只执行第一个且计数可见（沿用 `PlanExecuteHandler.java:146-151` 语义，若新端点有独立循环须测试）。
- **AC10 回归与全量门禁**：`mvnw verify` 四模块 0 failures/0 errors/0 skipped；既有断言/阈值/gold/分母未改；`scripts/gen_status.py --check`、`scripts/verify_doc_truth.py`、`scripts/check_coverage.py`、`scripts/verify_llm_replay.py`、`scripts/verify_answer_eval.py`、`scripts/eval_suites.py`、`scripts/verify_eval_judge.py` 等 CI 0-token 门禁全部 exit 0；若改前端源码，`npm ci && npm run typecheck && npm run build && npm test` 通过且 `static/buyer|workspace` 无 `git diff`/未跟踪漂移；若改 PS1，`check-ps-syntax.ps1` 通过。
- **AC11 证据与文档**：证据目录/`docs/EVIDENCE.md` 记录实际 HEAD SHA、`git status --short`、逐条命令与原始 stdout/exit code、测试计数与覆盖模块；不引用实现方自评；若新增 ADR 0095，README ADR badge 与 tracker/CODE_MAP 同步；ticket `Status`/`Handoff notes` 写关键决策、验证落点、三个现场追问；独立 Verifier 重跑全部 Verification commands。
- **AC12（条件）展示面**：若 D23-4 选 A，新端点返回的 `steps`/`proposal` 与既有 `plan`/`trace` 形状可被既有时间线消费且不改变既有 chat 的 UI 断言；若选 B，静态页对无 token/401/空结果/降级/越权有可区分状态，且不写 localStorage/Cookie/URL/日志，`StaticEntryExemptionTest` 仅新增断言、既有断言不变。

---

## 5. Verification commands 候选

```powershell
# 基线与卫生（每轮都跑）
git rev-parse HEAD
git status --short
git diff --check
gh api repos/shing26/shoppilot/commits/main --jq .sha   # 远端参照；网络失败须如实登记

# 全量 JVM（Windows PowerShell；Linux/CI 用 bash ./mvnw -B -ntp verify）
.\mvnw.cmd -B -ntp verify

# 定向回归（先由实现轮把类名落进契约，示例）
.\mvnw.cmd -B -ntp -pl shoppilot-tool-api,shoppilot-biz-mock,shoppilot-gateway -am test `
  -Dtest=AftercareToolSchemaTest,RefundEligibilityTest,RefundProposalToolTest,AftercareProposalFlowTest,AftercareProposalControllerTest `
  -Dsurefire.failIfNoSpecifiedTests=false

# 0-token / 文档真值 / 覆盖率（注意：都依赖上一次 verify 产生 surefire + jacoco 产物）
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_coverage.py
python scripts/verify_eval_judge.py
python scripts/eval_suites.py
python scripts/eval_autonomy.py
python scripts/verify_onepager.py
python scripts/eval_task.py
python scripts/retrieval_gate.py
python scripts/verify_retrieval_cases.py
python scripts/verify_agent_eval_cases.py
python scripts/verify_security_cases.py
python scripts/verify_llm_replay.py
python scripts/build_answer_cases.py --check
python scripts/verify_answer_eval.py

# 前端（仅当改 frontend-* 源码/产物；两个工程都按 CI 口径检查）
# 在仓库根执行（bash 语法；PowerShell 逐条 cd）
for app in frontend-workspace frontend-buyer; do
  (cd "$app" && npm ci --no-fund --no-audit && npm run typecheck && npm run build && npm test)
done
git diff --exit-code -- shoppilot-gateway/src/main/resources/static/workspace shoppilot-gateway/src/main/resources/static/buyer
git status --porcelain -- shoppilot-gateway/src/main/resources/static/workspace shoppilot-gateway/src/main/resources/static/buyer

# 若改 PowerShell 脚本
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
```

> 本仓是 Java/Spring Maven + Python 标准库脚本 + 两个 Vite/Vue 工程（vitest/npm），**无 pytest 套件**；不要套用 pytest 命令。活体脚本（如有）需本机 gateway/biz-mock/Ollama 等前置，属于“活体证据”，失败/缺前置必须如实记 SKIP/exit 2，不冒充通过，且不得在本只读阶段启动 infra。

---

## 6. Forbidden 候选（实现轮硬禁面）

1. **禁止改既有断言/阈值/CI 换通过**：不改 `eval/cases-part*.jsonl`、`eval/handoff-golden.jsonl`、答案/回放基线、判据脚本、`ToolSchemaGeneratorTest`/`ToolContractApprovalTest`/`ToolRiskTierTest`/`AgentRoleTest`/`HandoffGoldenSetTest`/`StaticEntryExemptionTest` 既有断言；不删/跳/弱化测试，不关 lint/typecheck，不改 `ci-subset.yml` 或 `check_coverage.py` 门槛；不为“整齐”改指标名/分母。
2. **禁止模型/密钥红线**：不调用官网 DeepSeek v4-pro 或任何官方 API key；不把任何真实 API key/token/口令写入仓库、`.env`、日志、响应或证据；只允许使用既有 `LlmGateway` 的授权配置（dev 的 OpenAI-compatible 既有配置 / local Ollama / replay）或已授权聚合通道。活体证据必须记录所用 profile/model，不得用 `MockLlmClient`/`DemoLlmClient` 冒充真实模型证据。
3. **禁止伪造工具调用/结果**：不得硬编码 `tool_result`、`plan` 步骤、`steps[]` 或“已查询/已判断/已生成”话术来绕过真实 `ToolDispatcher → BizMockClient → biz-mock` 调用；不得在模型未发 tool call 时补造调用；不得把 `applyRefund` 未受理说成“已提交/已退款”；`proposal` 不得写成资金已动。
4. **禁止资金语义扩大**：提案链路不得自动调用 `applyRefund`，不得创建 `Refund`/工单/outbox 或改订单状态；不得放宽 `ToolName.APPLY_REFUND` 的 `MONEY_WRITE`/HITL 分类；若提案参数含 `amountFen`，不得允许超订单实付或非正数。
5. **禁止越权/串号/脱敏回退**：禁止信任 body/query/header 的租户/买家身份；禁止为方便测试去掉 `findOwned`/`buyerOwned` 归属校验或新增匿名/无 internal-token 的 biz-mock 端点；禁止在资格/提案/响应/trace/AgentRun 输出原始手机号、详细地址、内部凭证；禁止改动 `AuthFilter` 既有放行规则（除显式新增静态入口并按 AC12）。
6. **禁止改冻结 ADR/术语/历史证据**：不改 `CONTEXT.md` 术语，不改既有 ADR 0001-0094 结论与 `docs/adr/` 历史文件，不移动/重命名/删除历史证据目录；不改 `docs/STATUS.md` 手写内容与 `README.md` 的判据/阈值语义；不提交 `logs/`、`hs_err_pid*.log`、`replay_pid*.log`、过期快照 `ShopPilot-项目梳理-20260913.md`；不清理 `target/`、`.tools/`、`.venv-loadtest/` 等本机目录。
7. **禁止夹带与越界**：不在本票顺手修 moa README（除非 owner 在 D23-5 选 B 并把对应文件写进 Allowed paths）；不修 PG 空参数复核（除非另开票）；不做票外重构、不合并能力包、不新增生产依赖/数据库迁移、不改既有 chat 的 prompt/工具面（除非 D23-1 选 B 并显式扩契约）；不启动/停止/重置 infra 容器。
8. **禁止实现方自宣通过**：无证据不得写 PASS；证据必须绑定 HEAD SHA + `git status --short`，由独立 Verifier 重跑；不得以“已通过/日志见上”替代原始命令输出。

---

## 7. Owner 决策问题（5 个，每个 ≥2 候选 + 推荐 + 理由；本草案不代答）

### D23-1 — 入口形态：独立 HTTP 端点、扩展 chat，还是仅 CLI/demo？

- **A. 新增独立认证 HTTP 端点 `POST /api/v1/support/aftercare/refund-proposals`（推荐）**：复用既有 Bearer 租户 JWT（`AuthFilter`）+ 内部 biz-mock 工具端点；返回结构化 `steps[]` + `toolResults[]` + `proposal`，内部可复用 `ToolDispatcher`/`LlmGateway` 的既有能力但**不走 chat 的 `expectedWrite=APPLY_REFUND` 与 prompt 规则 9**。
- **B. 扩展现有 `/api/v1/support/chat`（含 `/chat/stream`）工具面与 prompt**：用户在同一对话里走三步；但需要同步改 `Intent`/工具面/prompt（或规则映射），触及 `PlanExecuteHandler` 的写纠偏、`WriteClaimGuard`、既有 180 gold、答案/LLM 回放 cassette，回归面显著更大。
- **C. 仅 CLI/demo 脚本**（如 `scripts/verify-aftercare-*.ps1` 调工具与模型，不新增产品端点）：改动最小，但不是产品 API，难以承载鉴权/多租户/产品展示验收。
- **推荐 A**。理由：独立端点能明确隔离新业务链与既有退款写意图，结构化断言工具调用真实性，且不破坏 ADR 0045/0047 下的既有行为与 gold；C 不足以作为产品闭环。

### D23-2 — 模型调用：真实 LLM 生产路径 + 零网络测试，还是全流程零网络 mock？

- **A. 生产/活体走既有 `LlmGateway` 真实模型（沿用 `dev` 的 OpenAI-compatible 或 `local` Ollama；不新增供应商/客户端），CI 与 JVM 验收用确定性桩/重放（0 token）；活体证据另记 profile/model（推荐）**：满足“真实 Function Calling”，又不把额度/网络变成 CI 前置；夹具只 mock 模型/HTTP 边界，工具派发仍真实。
- **B. 全流程零网络 mock**（复用/新增 `DemoLlmClient`/`MockLlmClient` 固定脚本发出 tool call）：可复现、零额度；但只能证明编排管道，不能证明模型会选工具/填参数，且 `MockLlmClient` 明确是压测桩、`DemoLlmClient` 明确“仍是模板，不是真模型”。
- **C. 只走 `replay` cassette（缺卡 fail-closed）**：0 token 且固定模型输出；但新增工具/提示后的 cassette 必须先用授权真实模型录制并入库，录制本身仍是活体动作。
- **推荐 A**。理由：与仓内 `ADR 0001/0083` 分口径一致——“真实模型质量证据”与“0 token 门禁”分层，不能用脚本 mock 冒充真实模型 function calling。

### D23-3 — 范围：完整三段链（只读提案），还是先做查询+资格，或连退款一起自动发起？

- **A. 完整三段链 `queryOrderDetail → checkRefundEligibility → proposeRefund`，全程只读，不自动 `applyRefund`（推荐）**：满足“完整业务 Agent”的查询→判断→提案闭环；真正资金动作仍由用户/坐席走既有 `applyRefund` 受理 + 人工审核。
- **B. 先只做前两段（查询 + 资格判断）**：风险最低、工作量小；但还没“出提案”，未形成完整闭环，需要另开票补第三段。
- **C. 三段链 + 自动发起 `applyRefund`（提案即受理）**：不推荐；会把只读提案变成冻结订单/建工单/进入审批的资金动作，违背“提案”语义与既有 HITL 闸门（`Refund.java:115-122`；ADR 0047）。
- **推荐 A**。理由：owner 目标是完整业务 Agent，而“提案”本身应保持零资金副作用；如确需自动受理，必须另立 ADR 与审批/回滚设计，不在本票暗渡。

### D23-4 — 产品展示面：复用既有时间线，还是补独立页面？

- **A. 不新建独立页面；复用既有 `/buyer/` Agent Run 折叠时间线与 `/console.html` 时间线口吻，展示 `steps[]`/工具结果/提案的只读结构（推荐）**：已有 `ChatThread.vue:199` 与 `AgentRunRecorder` 的真实事件源，符合 B22 风格的过程时间线；默认只做后端结构化返回并视需要最小扩展 buyer 展示，不照搬 Warden 组件。
- **B. 新增无构建静态页 `/aftercare/`**（三段时间线 + 提案卡 + 失败/越权态）：产品演示更显性；但新增静态入口放行、`StaticEntryExemptionTest`、脚本/Playwright 与更多 UI 状态，范围变大，且容易和 Warden 重复造轮子。
- **C. 不做任何展示面，只保留 API/SSE/trace 与脚本输出**：最小；但 owner 关心的“Agent 在干活”可见性弱。
- **推荐 A**。理由：在不新增入口和前端工程的前提下，既复用现有真实时间线又满足产品口吻；若 owner 重视独立演示页，选 B 时再增加 §3.2 的静态页/放行/测试 Allowed paths。

### D23-5 — 是否顺手修 moa README 两处过期陈述？

- **A. 不顺手修，另开票（推荐）**：moa 不在本工作区/本仓证据链内，无法在本仓库基线复现或验证“两处过期”；跨仓修改需要独立基线、Allowed paths 与验证命令，混入 B23 会污染证据与 diff。
- **B. 本轮顺手修**：需要 owner 明确 moa 仓库路径与基线，并把对应 README 文件加入 Allowed paths；否则不能声称已验证。
- **推荐 A**。理由：遵守“一次只处理 frontier 上一个 ticket、不做票外夹带”；moa README 应单独立项，待 owner 给出仓库/基线后由对应负责人验证。

---

## 8. 修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-17 | v1 草案 | 只读勘察 `0bd08ce`（远端 main `d5cddc`，本地 fetch 失败、远端领先 5 提交）；实测现有 Function Calling 框架、订单/退款规则与冲突点、CI 真值门禁；给出三段链候选、窄 Allowed paths、12 条 AC、Verification commands、Forbidden 与 5 个 owner 决策；未改既有文件、未 commit/push、未起 infra | 协调方 B23 勘察任务；`AGENTS.md`；ADR 0045/0047/0072/0083 |

**草案结束。** 本文件不是冻结契约；冻结由协调方在 owner 对 §7 书面答复后执行，实现方不得以本草案开工。

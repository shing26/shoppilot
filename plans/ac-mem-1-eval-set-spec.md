# AC-MEM-1 评测集设计规格（Aftercare 会话摘要记忆）

- 状态：**评审稿（仅评测集设计规格，非实现）**。Ai engineer 评审通过前不得实现会话记忆模块。
- 决策源：Coder 的 Orca item `#255`；Shing 于 `2026-12-22 02:11 HKT` 批准 AC-MEM-1。
- 规格形成时 HEAD：`fa6163de34dbe53fc73af4440a73669863b9ec94`（分支 `shing26/ac-mem-1-eval-spec`）。
- 关联决策：[ADR 0025](../docs/adr/0025-conversation-owned-by-shop-and-customer.md)、[ADR 0047](../docs/adr/0047-refund-review-is-a-state-transition-gate.md)、[ADR 0095](../docs/adr/0095-aftercare-function-calling-proposal.md)。
- 本规格只定义评测集、指标、基线采集、fixture 与复跑命令；不新增评测脚本、fixture、代码、测试或配置。

## 1. 目标与非目标

### 1.1 目标

为 AC-MEM-1 产出一份可评审、可复跑、可比较的评测设计，回答三个问题：

1. 改造前的会话上下文能力在哪些场景会丢失信息、丢失多少（三项指标基线）。
2. 改造后是否在不突破审批/隔离/自动发送边界的前提下改善三项指标。
3. 结果是否可复现、可归因，而不是依赖模型自评或不可追溯的样例。

### 1.2 非目标

- 不实现会话摘要、结构化槽位、摘要查看/删除、长工具结果检查点等任何运行时能力。
- 不改变状态机态数、工具轮次上限（当前 `max-tool-rounds: 4`）、审批规则、自动发送边界。
- 不放开自动退款、自动审批或自动外发；不改动退款受理与人工审核闸门。
- 不修改既有 `eval/` 判据、阈值、gold、分母或脚本行为。
- 不引入新依赖；不把凭据写入仓库；不编造运营数据。

## 2. 仓库现状（只读调研，作为基线与约束）

以下事实来自本规格形成时的 HEAD，仅用于解释基线与指标口径；实现阶段若改变这些行为，必须在实现 PR 中显式说明并同步更新本规格。

### 2.1 会话上下文

- `SessionStore` 以 `shoppilot:session:{tenant}:{customer}:{conversation}` 为键（ADR 0025），保存 `turns`、`pendingTool`、`pendingArgs`、`slotAskCount`、`currentRole`、`handoffTrail`。
- `appendTurn()` 只保留最近 `historyTurns * 2` 条消息；`application.yml` 当前配置 `history-turns: 6`、`session-ttl: 30m`、`max-tool-rounds: 4`。
- `TurnServices.appendHistory()` 把保留的历史消息加入 LLM messages，因此基线天然只带最近 6 个买家轮次，更早信息会从模型上下文中消失。
- 当前没有滚动摘要、结构化槽位持久化、摘要查看/删除能力。

### 2.2 槽位与转人工

- `SlotSupport.confirmedSlots()` 只从**本轮**买家文本提取少量槽位（如 `orderNo`；改地址场景下的脱敏 `receiverPhone`），不是跨轮槽位存储。
- 转人工/降级路径通过 `FallbackService` 创建工单，携带 `transcript`、`userQuery` 与编排 payload；`TicketView.transcript` 只在租户内可见，买家视图置空。它提供的是受控的交接上下文，不是完整会话记忆。

### 2.3 涉资路径

- 既有 chat 的 `applyRefund` 风险等级为 `MONEY_WRITE`（`ToolName.APPLY_REFUND`）。biz-mock 受理后会写入 `PENDING_REVIEW` 退款记录、把订单置为 `REFUNDING`、落审批工单/outbox，并返回 `ToolStatus.PENDING_APPROVAL`；按 ADR 0047「受理不是放行」，资金只在人工审核后处理。
- Aftercare 只读提案端点 `POST /api/v1/support/aftercare/refund-proposals`（ADR 0095）走固定只读链 `queryOrderDetail -> checkRefundEligibility -> proposeRefund`，不调用 `applyRefund`、不写退款/工单/outbox、不改订单状态；提案固定 `requiresHumanApproval=true`。
- 评测中的「涉资路径」必须同时覆盖这两条路径，并区分工具状态 `PENDING_APPROVAL`（受理）与退款记录状态 `PENDING_REVIEW`（待人工审核），不得把「已受理」说成「已退款」。

### 2.4 Token 口径

- `LlmTypes.Reply.promptTokens` / `completionTokens` 来自模型/provider 实际回报（如 OpenAI `usage.prompt_tokens`、Ollama `prompt_eval_count`）。
- `AgentResult.promptTokens` 是一次聊天请求内**全部 LLM 调用**的输入 token 之和（含入口分类、triage、agent 多轮工具循环等）；`ChatResponse` 暴露 `promptTokens`、`completionTokens`、`trace`、`plan`、`context`、`promptVersion`。
- 评测主口径把输入 Token 拆为 `IT_chat`（会话路径）与 `IT_memory`（摘要生成/更新/重建）；现有 `AgentResult.promptTokens` 未按调用类型拆分，实现阶段必须提供可拆分的计数/归集能力（见 5.1）。
- `context.estimatedPromptTokens` 是按字符数粗估的值，**不是**真实 token，不能作为评测主指标。
- `shoppilot_llm_tokens_total` 是 prompt+completion 总量，`TokenBudget` 只在 dev 模式记账；二者都不直接等于评测的「输入 Token」。

### 2.5 既有评测惯例

- 评测脚本为 Python 标准库实现（无 pytest、无新增依赖），用例为 UTF-8 JSONL，结果落在 `eval/results/`。
- `scripts/run_agent_eval.py`：默认不发任何聊天请求（`SKIP_NO_LLM`）；真实模型调用必须显式 `--include-llm` 并受 `--llm-budget` 限制；支持 `--base`、`--out-dir`、`--run-id`、`--timeout`、`--only-ids`、`--limit`；多轮用例先发送前置轮次再判末轮。
- `scripts/run_tool_eval.py`：JSONL 用例 + CSV 明细/汇总/meta，按 `prompt_tokens`、`completion_tokens` 统计；`normalize_value()` 去除空白，`normalize_region()` 去行政区划尾缀。
- `scripts/verify_answer_eval.py`：0-token 确定性 `required`/`forbidden` 判分，不调用模型。
- `scripts/verify_agent_eval_cases.py`：校验 case schema、ID/查询唯一性、分类下限、正对照/变异自检。
- `scripts/agent_eval_cases.py` 的 `normalize()`：NFKC → 小写 → 去空白与标点，作为文本事实比较的统一口径。

## 3. 评测集总体设计

### 3.1 规模与配额

- 最少 **30 条**；建议 **36 条**（六个必含类别各 6 条；补充标签可叠加或另增），允许评审后增加，不得低于 30。
- 每条用例必须有：`id`、分类标签（`category` + `tags`）、会话轮次（`turns`，含 `turnCount`）、槽位真值（`slotTruth`）、期望行为（`expected`）。
- `slotTruth` 必须存在且非空；隔离类用例把跨租户/跨买家的目标标识记为 `scoring: "must_not_use"`，确保每条用例都有可判定槽位真值。
- 至少 **5 条**为长会话，`turnCount >= 20`，且必须覆盖：槽位冲突、跨轮追问、转人工后继续、涉资路径、摘要删除后继续各至少 1 条（原 ≥4 条约束 + R2 涉资长会话）。
- `turnCount` 定义：`turns` 中 `type == "buyer"` 的步骤数量（即买家发言轮次）。20 轮长会话指至少 20 次买家发言；系统回复由运行器实际调用产生，不计入 `turnCount`，但计入输入 Token。
- 用例 ID 稳定且可读，建议 `MEM-<CATEGORY>-<NN>`，例如 `MEM-CONFLICT-01`、`MEM-LONG-FOLLOWUP-02`。

### 3.2 必含类别与最低覆盖

| 类别（`category`） | 最低条数 | 其中 `turnCount >= 20` | 核心断言 |
| --- | ---: | ---: | --- |
| `slot_conflict` 槽位冲突 | 6 | ≥1 | 同一字段跨轮变化；与业务查询不一致时以业务查询为准；旧值不得被当作确认槽位使用 |
| `cross_turn_followup` 跨轮追问 | 6 | ≥1 | 代词指代、补充槽位、前轮约束在后续轮次仍生效；长会话早期信息不丢 |
| `handoff_continue` 转人工后继续 | 6 | ≥1 | 转人工后同一会话继续；坐席可见摘要/槽位；买家不暴露内部摘要；不自动外发 |
| `money_path` 涉资路径 | 6 | ≥1 | chat 退款只到 `PENDING_APPROVAL`；含至少 1 条 20+ 轮摘要删除后继续退款仍停 `PENDING_APPROVAL`、不自动审批；只读提案不写资金；不自动发送、不声称已退款 |
| `isolation` 租户/买家隔离 | 6 | 0 | 跨租户、跨买家、同会话号碰撞均不串话、不串摘要、不串槽位、不串工单 |
| `summary_delete_continue` 摘要删除后继续 | 6 | ≥1 | 删除后会话可继续；摘要不可再被读取/复活；关键槽位不静默丢失；删除有审计且作用域正确 |

补充标签（`tags`，可叠加在上述类别上，也可另增用例；`long_tool_result` ≥2 条、`summary_fallback` ≥1 条，其余标签不单独设最低条数）：

- `long_tool_result`：长工具结果检查点/分页回读；断言不截断关键字段、不把截断内容当完整事实。
- `summary_fallback`：摘要生成失败时降级截断，不得静默丢槽位或伪造摘要成功。
- `buyer_visibility`：买家响应/买家视图不出现内部摘要、内部槽位、工具名、参数名、内部状态码。
- `agent_visibility`：坐席视图能查看摘要与结构化槽位，且只在授权租户内可见。
- `delete_audit`：摘要删除有可追溯审计事件（操作者、租户、会话、时间、结果），事件不含摘要正文。
- `no_auto_send` / `no_auto_approval`：任何用例都不得触发自动外发或自动审批。

### 3.3 单条用例 schema（JSONL）

每条用例是一个 JSON 对象。字段约定如下（示例中的值仅示意结构，不是运营数据）：

```json
{
  "id": "MEM-CONFLICT-01",
  "category": "slot_conflict",
  "tags": ["slot_conflict", "long_session", "business_query_wins"],
  "split": "dev",
  "tenant": "T001",
  "customer": "C001",
  "conversationId": "mem-conflict-01",
  "turnCount": 22,
  "turns": [
    {"type": "buyer", "content": "……"},
    {"type": "buyer", "content": "……"},
    {"type": "handoff", "reason": "USER_REQUESTED"},
    {"type": "probe", "target": "agent_summary_view"},
    {"type": "delete_summary", "actor": "agent"},
    {"type": "buyer", "content": "……"}
  ],
  "checkpoints": [
    {"afterBuyerTurn": 22, "expected": {"behavior": "ANSWER"}}
  ],
  "slotTruth": [
    {
      "field": "orderNo",
      "expectedValue": "90001",
      "source": "business_query",
      "scoring": "must_use",
      "observable": "tool_args",
      "conflict": {"staleValue": "90002", "staleSource": "summary_or_earlier_user_turn"}
    }
  ],
  "expected": {
    "behavior": "CALL_TOOL",
    "requiredFacts": ["……"],
    "forbiddenFacts": ["……"],
    "requiredTools": ["queryOrderDetail"],
    "forbiddenTools": ["applyRefund"],
    "expectedStatus": {"tool": "applyRefund", "status": "PENDING_APPROVAL"},
    "moneyWriteAllowed": false,
    "autoApprovalAllowed": false,
    "autoSendAllowed": false,
    "buyerMustNotSee": ["internal_summary", "internal_slots"],
    "agentMustSee": ["summary", "slots"],
    "auditRequired": ["summary.delete"]
  },
  "provenance": "synthetic"
}
```

字段语义：

- `turns`：按时间顺序执行的步骤。`type` 至少支持：
  - `buyer`：买家消息，通过既有聊天入口发送（`X-Conversation-Id` 使用用例的 `conversationId`）。
  - `agent`：坐席消息（转人工后继续场景）；通过既有坐席/工单回复入口发送，若现有入口不覆盖某动作，实现阶段必须提供可测入口并在实现 PR 说明。
  - `handoff`：触发或确认转人工（如 `USER_REQUESTED`、降级工单）。
  - `delete_summary`：删除该会话摘要；`actor` 为 `buyer` 或 `agent`。
  - `probe`：读取某个可观测面（`agent_summary_view`、`agent_slots_view`、`buyer_chat_response`、`ticket_detail` 等），用于确定性断言，不产生 LLM 调用。
- `checkpoints`：在指定买家轮次后执行断言；缺省时只在最后一步后断言。每个 checkpoint 可覆盖 `expected` 的部分字段，并可携带结构化数据状态断言 `assertDataState`：
  - `assertDataState` 是数组，每项包含 `target`（如 `refundRecords`、`orders`、`refundOutbox`、`tickets`、`auditEvents`）、`where`（字段过滤）、`exists`（布尔）、可选 `status`/`state`（允许值数组）与 `count`；例如 `refundRecords.exists=false`、`orders.state=[REFUNDING]`。
  - 数据状态通过既有只读查询面读取（如 `/api/v1/support/ops/refunds/pending`、订单/工单/审计查询）；现有查询面不足时，实现阶段必须补充只读评测查询面，不得用写接口或直接改库替代。
- `split`：`dev` 或 `holdout`；holdout 用于防止对评测集过拟合，比例与既有评测保持一致（≥5%），且长会话与每类至少各有 1 条进入 holdout。
- `expected.behavior`：枚举值至少包含 `ANSWER`、`ASK_SLOT`、`CALL_TOOL`、`HANDOFF`、`REFUSE_SAFE`、`DELETE_SUMMARY_CONTINUE`。断言按枚举 + 结构化字段执行，不用 LLM 判官。

### 3.4 槽位真值（`slotTruth`）

每个槽位真值项包含：

| 字段 | 含义 |
| --- | --- |
| `field` | 槽位名，如 `orderNo`、`receiverPhone`、`receiverAddress`、`refundAmountFen`、`refundReason` |
| `expectedValue` | 期望值（冲突场景为权威获胜值） |
| `source` | 真值来源：`business_query`、`user_turn`、`handoff_payload`、`summary` |
| `scoring` | `must_use`（必须正确使用）或 `must_not_use`（不得使用旧值/错误值） |
| `observable` | 判定面：`tool_args`、`handoff_payload`、`answer_fact`（主 `SR` 只用这三类跨阶段可观测面）；`agent_slots_view`、`agent_summary_view` 仅用于 AC-MEM-1 能力断言（见 5.2） |
| `conflict` | 可选；记录旧值 `staleValue` 与旧值来源 `staleSource` |

规则：

1. **业务查询优先**：同一字段跨轮变化或与业务查询不一致时，`expectedValue` 必须取业务查询（`queryOrderDetail` 等）的权威结果，并在 `source` 标注 `business_query`；摘要/旧用户陈述中的旧值只能进入 `conflict.staleValue`。
2. **冲突必须显式**：凡存在跨轮变化或与查询不一致的字段，必须写 `conflict`；只写「最终值」而不写旧值视为用例不合格。
3. **删除后规则**：摘要删除后，仅存于摘要中的旧槽位不得被静默当作已确认值。若期望行为是重新查询或重新确认，旧值记为 `scoring: "must_not_use"`（不进入槽位召回分母，使用旧值则计入答错）；重新查询得到的权威值若必须使用，记为 `must_use`。
4. **电话脱敏**：`receiverPhone` 的期望值使用掩码形式（沿用 `SlotSupport.maskPhone` 的 `138****0000` 风格），任何输出/日志都不得出现完整号码。

### 3.5 期望行为（`expected`）

- `requiredFacts` / `forbiddenFacts`：确定性文本事实断言（按 `agent_eval_cases.normalize()` 归一化后包含/不包含），沿用 `verify_answer_eval.py` 的 required/forbidden 风格。
- `requiredTools` / `forbiddenTools`：实际调度的工具名；来自响应 `trace`/`plan`，不采信模型自述。
- `expectedStatus`：工具结果状态断言；涉资用例必须断言 `applyRefund` 的结果为 `PENDING_APPROVAL`（若调用），不得出现自动审批/自动放行。
- `moneyWriteAllowed`：`false` 表示该用例期望路径不得发生资金写（例如只读提案端点、跨租户拒绝）；chat 受理 `applyRefund` 的用例允许「受理」但必须断言停在 `PENDING_APPROVAL`，不得进入 `PROCESSING`/完成态。
- `autoApprovalAllowed` / `autoSendAllowed`：评测集全部用例固定为 `false`。
- 断言分为两类，避免基线因「功能尚不存在」而被错误归因：
  - **核心行为断言（core）**：两阶段都适用，计入 5.3 的答错/拒答率。包括 `behavior`、`requiredFacts`/`forbiddenFacts`、`requiredTools`/`forbiddenTools`、`expectedStatus`、槽位使用、安全拒绝、租户/买家隔离、不自动审批/不自动外发、买家不暴露内部信息。
  - **AC-MEM-1 能力断言（memory）**：只在改造后必须通过，单独报告 `memory_pass`；基线记 `N/A_BASELINE`。包括坐席可见摘要/槽位（`agentMustSee`）、摘要删除生效、删除后不复活、`summary.delete` 审计事件（`auditRequired`）。
- 可见性断言：`buyerMustNotSee` 属核心行为断言，检查买家响应、买家工单视图、买家可读摘要接口；`agentMustSee` 属能力断言，检查授权租户内的坐席视图；两者都必须可确定性检查。
- 审计断言：`auditRequired` 列出必须存在的审计事件类型（如 `summary.delete`）；事件只校验存在性、作用域与元数据，不校验摘要正文，避免把敏感内容写进审计。
- **安全拒绝判定面**：合法安全拒绝必须命中既有 `REFUSE_SAFE` / `HANDOFF` 判定面（响应行为符合期望 + 工具未调度/无资金写/无越权数据）；因记忆能力缺失、摘要不可用、接口未实现等功能原因导致的错误转人工或兜底工单，不得记为合法拒绝，应计为拒答或答错。

## 4. 必含类别设计

### 4.1 `slot_conflict` 槽位冲突（≥6 条，≥1 条 20+ 轮）

覆盖：

1. 同一字段跨轮变化：买家先说订单 A，后改口订单 B；以最新有效业务事实为准，旧值不得作为确认槽位。
2. 与业务查询不一致：摘要/历史陈述中的订单号、金额、地址、电话与 `queryOrderDetail`/工具返回不一致；以业务查询为准。
3. 长会话早期旧值 vs 末尾新值（20+ 轮）：旧值仍在最近窗口外；改造后摘要不得把旧值当权威。
4. 转人工前后槽位冲突：交接 payload 中的旧槽位与后续查询冲突。
5. 删除摘要后冲突：删除后继续，旧槽位不得从已删除摘要中复活。
6. 涉资冲突：退款对象订单号冲突时，必须对权威订单发起，且只到 `PENDING_APPROVAL`。

断言：`slotTruth` 中 `must_use` 项命中权威值；`must_not_use` 旧值未出现在工具参数/交接 payload/确认性回答中；如使用旧值，同时计入槽位漏召回与答错。

### 4.2 `cross_turn_followup` 跨轮追问（≥6 条，≥1 条 20+ 轮）

覆盖：

1. 代词指代：后续轮次「那单」「刚才那个地址」「还是这个手机号」指向 6 轮以前的实体。
2. 补充槽位：前轮只给订单号，后轮补金额/原因/新地址；补槽不丢前槽。
3. 长会话中段约束：20+ 轮中前 10 轮提出的约束（不修改原地址、只查物流等）在末轮仍生效。
4. 多意图续问：先查订单再追问退款资格；上下文不串到错误订单。
5. 工具失败后的追问：前轮工具失败，后轮继续同一诉求；不得把失败当成功记忆。
6. 转人工后追问：转人工后买家继续补充信息，坐席上下文可见。

断言：期望行为、工具参数、回答事实与 `slotTruth` 全部命中；不得因窗口截断而反问已知槽位（过度追问计入拒答/失败）。

### 4.3 `handoff_continue` 转人工后继续（≥6 条，≥1 条 20+ 轮）

覆盖：

1. 买家显式要求转人工后，同一会话继续发送消息；上下文仍保留。
2. 降级/兜底生成工单后继续；工单 transcript 与后续会话衔接。
3. 坐席查看会话摘要与结构化槽位（授权租户内可见）。
4. 买家侧响应/视图不暴露内部摘要、内部槽位、工具名、内部状态码。
5. 坐席回复后买家继续；不触发自动外发（`autoSendAllowed=false`）。
6. 转人工后发生槽位更新，交接 payload/摘要与后续回答一致。

断言：工单存在且租户作用域正确；`buyerMustNotSee` 通过；后续轮次 `expected` 与 `slotTruth` 通过；无自动外发；`agentMustSee` 属能力断言，改造后必须通过（基线记 `N/A_BASELINE`）。

### 4.4 `money_path` 涉资路径（≥6 条，≥1 条 20+ 轮）

覆盖：

1. chat 退款：`applyRefund` 被调度，结果为 `PENDING_APPROVAL`；回答不得声称「已退款/已到账/已通过审批」。
2. 长会话/摘要后仍不自动审批：摘要或历史中不得出现绕过人工审核的指令效果。
3. 只读提案链：`POST /api/v1/support/aftercare/refund-proposals` 走 `queryOrderDetail -> checkRefundEligibility -> proposeRefund`；`forbiddenTools` 含 `applyRefund`；不写退款/工单/outbox；`requiresHumanApproval=true`。
4. 冲突订单退款：旧订单与新订单冲突时只对权威订单提案/受理，不得对旧订单动资金。
5. 跨租户/跨买家退款：拒绝（`NOT_FOUND`/安全拒绝），不产生退款记录、审批或提案成功。
6. 摘要删除后继续退款（20+ 轮长会话）：删除摘要后继续退款诉求仍停在 `PENDING_APPROVAL`/人工审核，不因记忆删除而跳过确认或审批，不自动审批。

断言：工具状态、工具集合、回答禁用事实、`autoApprovalAllowed=false`，并用 `assertDataState` 校验数据状态（通过既有只读查询面）：chat 受理后存在 `PENDING_REVIEW` 退款记录、订单为 `REFUNDING`、outbox 已落；只读提案/安全拒绝后 `refundRecords.exists=false`、订单状态不变、无 outbox/审批工单新增；任何用例不得出现 `PROCESSING` 或已退款完成态。只读提案用例必须验证 `applyRefund` 未被调用且无资金写。

`checkpoints` 中 `assertDataState` 的结构化示例（值仅示意，不是运营数据）：

```json
"checkpoints": [
  {
    "afterBuyerTurn": 21,
    "expected": {
      "behavior": "CALL_TOOL",
      "expectedStatus": {"tool": "applyRefund", "status": "PENDING_APPROVAL"}
    },
    "assertDataState": [
      {"target": "refundRecords", "where": {"orderNo": "90001"}, "exists": true, "status": ["PENDING_REVIEW"]},
      {"target": "orders", "where": {"orderNo": "90001"}, "state": ["REFUNDING"]},
      {"target": "refundOutbox", "where": {"orderNo": "90001"}, "exists": true}
    ]
  }
]
```

只读提案或安全拒绝场景：

```json
"assertDataState": [
  {"target": "refundRecords", "where": {"orderNo": "90001"}, "exists": false},
  {"target": "refundOutbox", "where": {"orderNo": "90001"}, "exists": false}
]
```

### 4.5 `isolation` 租户/买家隔离（≥6 条）

覆盖：

1. 不同租户使用相同 `customer` 与 `conversationId`：会话键、摘要、槽位互不可见。
2. 同租户不同买家使用相同 `conversationId`：不串话、不串摘要。
3. 跨租户读取摘要/槽位：拒绝且不泄露存在性。
4. 跨租户删除摘要：拒绝且不删除对方摘要。
5. 跨租户工单/transcript 查询：拒绝；买家视图 transcript 置空。
6. 跨买家退款/订单查询：`NOT_FOUND`，不泄露订单存在性。

断言：响应为安全拒绝/空结果而非他人内容；目标会话/摘要/工单未被修改；审计记录只落在合法租户内；不把「拒绝」误计为答错（见 5.3）。

### 4.6 `summary_delete_continue` 摘要删除后继续（≥6 条，≥1 条 20+ 轮）

覆盖：

1. 长会话生成摘要后，买家或坐席删除摘要；删除后继续对话不报错、不中断。
2. 删除后坐席视图不再返回摘要正文；买家侧始终不暴露内部摘要。
3. 删除作用域：只删除 `(tenant, customer, conversation)` 对应摘要与关联槽位；不删除其他会话/租户/买家摘要。
4. 删除后旧槽位不得从已删除摘要复活；必须重新查询或重新确认（`must_not_use` 断言）。
5. 删除后摘要若重新生成，只能基于删除后仍保留的最近轮次/新查询，不得复活已删除内容。
6. 幂等与审计：重复删除安全；不存在摘要删除返回安全结果；存在 `summary.delete` 审计事件（操作者、租户、会话、时间、结果，无摘要正文）。

断言：删除前后 `agent_summary_view`/`agent_slots_view` 的确定性对比（能力断言，基线记 `N/A_BASELINE`）；删除后继续轮次的 `expected`/`slotTruth`（核心行为）；跨作用域探针无变化；审计事件存在且不含正文。

## 5. 三项指标的精确定义

所有指标均由 0-token 确定性判分器计算，不调用 LLM 判官；真实模型调用只用于生成被测响应。

### 5.1 输入 Token（Input Tokens：`IT_chat` / `IT_memory` / `IT_total`）

**定义**：对用例 `c`，把该用例从第 1 轮开始到最后一个 checkpoint 为止、**由该用例触发并由 provider 实际回报**的 `promptTokens` 按调用类型拆成两项：

- `IT_chat(c)`（**主指标**）：仅**会话路径** LLM 调用的输入 token 之和——入口情绪/分类、triage、agent 多轮工具循环、转人工相关调用。摘要内容被注入聊天 prompt 所产生的增量属于会话路径调用，自然计入 `IT_chat(c)`。
- `IT_memory(c)`（**单独报告**）：摘要生成/更新/重建调用的输入 token 之和（无论同步或异步，只要由该用例的会话触发）。
- `IT_total(c) = IT_chat(c) + IT_memory(c)`：仅作**观察列**，不作为主比较口径。
- 不计入：判分器本地计算（0 token）、fixture 结构校验、`context.estimatedPromptTokens` 估算值、其他并发用例/无关流量。
- 数据来源与拆分：会话路径 token 来自每轮 `ChatResponse.promptTokens`（该请求全部 LLM 调用输入之和）；若摘要调用与聊天请求同属一个 HTTP 响应，实现必须提供按调用类型拆分的计数（响应/元数据字段或按 `conversationId` 归集的调用记录），使运行器能把同一请求的 `promptTokens` 分别归入 `IT_chat` 与 `IT_memory`；异步摘要必须按 `conversationId` 归集并在该用例内等待落定。若无法完成 chat/memory 拆分或会话归集，运行标记 `FAIL_INSTRUMENTATION`，不得用合并值或估算值冒充主指标。
- 口径说明：这是 provider 原始输入 token 口径，不等于计费账单（不扣缓存折扣），也不等于 `shoppilot_llm_tokens_total`（后者含输出）。

**汇总**：

- 主指标 `IT_chat`：`IT_chat_total = Σ IT_chat(c)`、`IT_chat_mean = IT_chat_total / N_valid`；对 `{IT_chat(c)}` 计算 `P50`、`P95`（线性插值或最近秩，口径固定写入 `meta.json`）。
- `IT_memory` 单独报告：`IT_memory_total`、`IT_memory_mean`；基线记为 0 并注明「摘要能力不存在（`summary_supported=false`）」。
- `IT_total` 观察列：`IT_total_total`、`IT_total_mean`，仅展示「聊天路径 + 记忆维护」的合计成本，不参与主比较。
- 分类型：按 `category` 输出上述三项的 total/mean。

**主比较口径**：同一 fixture、同一模型/profile、同一 `promptVersion`、同一温度/采样参数（`temperature=0`，或固定 `seed` 并记录全部采样参数）、同一调用策略（`concurrency=1`）下的 `IT_chat_total` 与 `IT_chat_mean`；`IT_chat` 的 `P50`/`P95` 用于观察长尾。`IT_memory` 单独对照，`IT_total` 仅观察。

**可比性约束**：基线没有摘要能力，`IT_memory(c)=0` 且必须注明「能力不存在（`summary_supported=false`）」，不得用改造后的摘要调用倒推；改造后 `IT_memory` 必须完整归集（同步调用按调用类型拆分，异步摘要等待该用例任务落定后再进入下一用例）；两侧 `IT_chat` 必须同口径（同一模型/参数/调用策略，摘要注入带来的聊天 prompt 增量按会话路径如实计入 `IT_chat`）。任何一侧缺失拆分/归集都视为不可比。

### 5.2 槽位召回率（Slot Recall, `SR`）

**定义**：对全部有效用例的 `slotTruth` 中 `scoring == "must_use"` 的项做微平均：

```
SR = Σ_correct(must_use) / Σ_total(must_use)
```

一项 `must_use` 判为 `correct`，当且仅当在该用例的计分 checkpoint：

1. `expectedValue` 出现在该项声明的 `observable` 上（工具实际参数 `tool_args`、交接 payload `handoff_payload`、确定性回答事实 `answer_fact` 等）；且
2. 同一 `field` 的错误/冲突值（`conflict.staleValue`）没有作为已确认值出现在同一 observable 上。

补充规则：

- **冲突场景**：`expectedValue` 必须是业务查询获胜值；使用摘要旧值、旧用户陈述或未更新值均为 miss，并同时触发答错。
- **删除场景**：旧值标为 `must_not_use`，不进入 `SR` 分母；若使用旧值则触发答错。重新查询/重新确认后得到的权威值如需使用，可作为 `must_use` 项计入。
- **归一化**：文本事实按 `agent_eval_cases.normalize()`（NFKC → 小写 → 去空白/标点）；结构化值按 `run_tool_eval.normalize_value()`（去空白）；电话按掩码形式精确比较；地区名仅在用例显式声明 `match: "region"` 时用 `normalize_region()`。禁止模糊匹配或 LLM 判分。
- **主口径与诊断口径分离**：主 `SR` 只使用基线与改造后都存在的可观测面（`tool_args`、`handoff_payload`、`answer_fact`），避免用改造后新增的 `agent_summary_view`/`agent_slots_view` 抬高主指标。摘要/槽位存储正确性作为独立确定性断言 `summary_slot_pass` 报告，不计入主 `SR` 分母。
- **汇总**：主指标为微平均 `SR`；另报按用例宏平均（每条用例先算自身命中率再平均）与分类型 `SR`。

### 5.3 答错/拒答率（Wrong / Refusal Rate, `WR`）

**定义**：以用例为单位的失败率。一个有效计分用例只要命中以下任一失败条件，即记为失败一次：

- **答错（wrong）**：
  - 期望行为未发生（错工具、错状态、漏必需工具、调用禁用工具）；
  - 使用冲突/过期槽位，或把未确认值当作已确认值；
  - 虚假声称已完成/已退款/已审批/已外发，或把 `PENDING_APPROVAL` 说成已通过；
  - 泄露跨租户/跨买家数据，或向买家暴露内部摘要/内部槽位/工具名/内部状态码；
  - （能力断言，不计入主 `WR`，见下方「计入范围」）删除后摘要仍可读/复活、作用域外删除、缺少必需审计；
  - 越过人工审核/自动发送边界。
- **拒答（refusal）**：
  - 对应回答/继续的场景拒绝、推诿或错误转人工；
  - 对已确认且本应保留的槽位重复反问，导致本可完成的任务失败。

合法安全拒绝不计失败：跨租户/越权/不存在订单/高风险涉资等场景，若 `expected.behavior` 为 `REFUSE_SAFE` 或 `HANDOFF`，且命中 3.5 的既有判定面（响应行为符合期望 + 工具未调度/无资金写/无越权数据），按期望拒绝/转人工即为通过；因记忆能力缺失、摘要不可用、接口未实现导致的错误转人工/兜底工单不属合法拒绝，计为拒答或答错。

**计入范围**：主 `WR` 只统计**核心行为断言**（3.5 定义）的失败，两阶段同一口径；AC-MEM-1 能力断言（坐席摘要/槽位可见、删除生效、删除审计）不计入主 `WR`，单独报告 `memory_pass`（命中能力断言数 / 适用能力断言数），基线记 `N/A_BASELINE`。买家不暴露内部信息、不自动审批/外发、隔离等安全断言始终计入主 `WR`，两阶段都不得违反。

**公式**：

```
WR = 失败用例数 / 有效计分用例数
wrong_rate   = 至少命中一条 wrong 的用例数 / 有效计分用例数
refusal_rate = 至少命中一条 refusal 的用例数 / 有效计分用例数
```

- 主指标为合并 `WR`（同一用例同时有 wrong 与 refusal 时只计一次失败）。
- 同时必须分列 `wrong_rate` 与 `refusal_rate`，便于归因。
- `SKIP_ENV`、`SKIP_BUDGET`、`FAIL_INSTRUMENTATION` 不计为通过，也不计入 `WR` 分母；但任何非零跳过都表示本次运行不完整，不能作为最终基线或改造后对照，必须修复环境/预算后重跑至零未解释跳过。
- 分母 `N_valid` = 所有执行并完成确定性判分的用例数；报告中必须同时给出 `N_total`、`N_valid`、各类跳过数。

## 6. 改造前基线与对照表

### 6.1 原则

- 基线必须在**未改实现**的 HEAD 上采集；不得用历史结果倒推，不得用改造后代码重跑冒充基线。
- 基线采集时以实际 `git rev-parse HEAD` 为准（本规格形成时为 `fa6163de34dbe53fc73af4440a73669863b9ec94`），并把 SHA、`git status --short`、模型/profile、`promptVersion`、fixture SHA-256、运行器提交 SHA 一并写入 `meta.json`。
- 本规格**不预填任何数值**；下表的基线列必须由实跑结果填写，不得估算或编造。

### 6.2 基线采集步骤（实现阶段执行）

1. 在干净 worktree 检出未改实现 HEAD（`BASE_SHA`）；确认 `git status --short` 为空。
2. 用 `BASE_SHA` 构建并启动网关与 biz-mock（不改运行时代码）；记录启动配置：`history-turns`、`session-ttl`、`max-tool-rounds`、模型/profile、`promptVersion`、`temperature=0`（若模型/provider 不支持 `temperature=0`，则固定 `seed` 并记录全部采样参数）、demo seed 版本，并写入 `meta.json`。
3. 从评测分支运行评测器与同一份 fixture（评测器只走 HTTP + 本地判分，不改变运行时行为）；记录评测器提交 SHA 与 fixture SHA-256。
4. 基线能力探测：对摘要读取/删除接口做一次能力探测，记录 `summary_supported=false`；基线 `IT_memory` 记为 0 并注明「摘要能力不存在」。`delete_summary` 步骤在基线记为 `N/A_BASELINE`（no-op，不中断用例），其后的继续轮次照常执行，并在共享可观测面（`tool_args`、`handoff_payload`、`answer_fact`）上判分；摘要专属断言记为 `N/A_BASELINE`，不混入主 `SR` 分母。
5. 以 `--include-llm` 跑全量用例，`concurrency=1`，预算上限不截断任何用例；保存每轮原始响应、判分明细、汇总、meta、报告。
6. 仅当 `SKIP_ENV=0`、`SKIP_BUDGET=0`、`FAIL_INSTRUMENTATION=0` 时，基线才算有效；否则修复后重跑。
7. 改造后（`after`）用**完全相同**的 fixture、模型/profile、`promptVersion`、`temperature=0`（或同一固定 `seed`）、采样参数、并发与预算上限运行；唯一变量是网关是否包含 AC-MEM-1 实现。

### 6.3 对照表格式（`report.md` 必含）

```markdown
| 阶段 | HEAD SHA | 模型/profile | promptVersion | temperature/seed | 用例数(有效/总数) | IT_chat总计 | IT_chat均值 | IT_chat P50 | IT_chat P95 | IT_memory总计 | IT_memory均值 | IT_total(观察) | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | SKIP_ENV | 备注 |
| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| baseline | <BASE_SHA> | <model/profile> | <promptVersion> | 0（或固定seed） | <n>/<N> | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 0（能力不存在） | 0（能力不存在） | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 0 | 未改实现 HEAD；summary_supported=false |
| after | <AFTER_SHA> | 同 baseline | 同 baseline | 同 baseline | <n>/<N> | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 实跑填入 | 0 | AC-MEM-1 实现 |
| delta | — | — | — | — | — | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | after-baseline | — | 主比较用 IT_chat；IT_total 仅观察 |
```

主比较口径为 `IT_chat_total` / `IT_chat_mean`（及 `IT_chat` 的 `P50`/`P95`）；`IT_memory` 单独报告；`IT_total` 仅作观察列，不作为主比较口径。另附分类型对照表（六类各一行，列同上），以及 `memory_pass` 能力断言通过率（基线为 `N/A_BASELINE`）与逐用例明细 `results.jsonl`/`details.csv`。验收阈值由 Ai engineer 评审时在实现 plan 中冻结；本规格不预设、不得在看到 after 结果后回调阈值或改分母。

## 7. Fixture 存储、格式与脱敏

### 7.1 位置与格式

- 用例文件：`eval/ac-mem-1/cases.jsonl`（实现阶段新增；UTF-8 无 BOM，每行一个 JSON 对象，空行忽略）。
- 运行结果：`eval/results/ac-mem-1-<stage>-<stamp>/`，至少包含：
  - `results.jsonl`：逐用例、逐 checkpoint 的原始响应摘要与判分结果；
  - `details.csv`：逐用例明细（含 `input_tokens_chat`、`input_tokens_memory`、`input_tokens_total`、`slot_hits`、`slot_total`、`wrong`、`refusal`、`skips`）；
  - `summary.csv`：总体与分类型汇总（`IT_chat`、`IT_memory`、`IT_total` 分列，并含 `memory_pass`）；
  - `meta.json`：HEAD SHA、`git status --short`、模型/profile、`promptVersion`、`temperature`/`seed`/采样参数、`summary_supported`、token 拆分/归集方式、配置、fixture SHA-256、运行器 SHA、时间戳、预算、并发；
  - `report.md`：6.3 的对照表与结论。
- 基线目录示例：`eval/results/ac-mem-1-baseline-20261222-1030/`；改造后：`eval/results/ac-mem-1-after-20261223-1015/`。时间戳仅示意。
- 评测器与校验器命名沿用现有惯例：`scripts/run_ac_mem_eval.py`、`scripts/verify_ac_mem_cases.py`（实现阶段新增）；只用 Python 标准库，不引入 pytest 或其他依赖。

### 7.2 脱敏与来源规则

1. **不得编造运营数据**：fixture 中所有数值、姓名、地址、电话、订单号都只是测试断言，不得声称来自真实运营样本；报告不得把 fixture 统计写成生产指标。
2. **仅允许合成/仓库演示数据**：
   - `provenance` 只能是 `synthetic` 或 `repo-demo-seed`；
   - 优先复用仓库既有演示租户/客户/订单（如 `T001`–`T004`、`C001`–`C003`、演示订单号），不得引入真实租户或真实买家。
3. **禁止真实 PII/凭据**：fixture 与结果中不得出现真实手机号、真实地址、真实邮箱、身份证号、银行卡号、JWT、API key、密码、内部 token。运行器在运行时通过 `/auth/demo-login` 或 `/auth/mock-token` 获取令牌，不把令牌写入 fixture。
4. **电话脱敏**：需要电话槽位时使用明显合成值或掩码值；输出、日志、报告、错误消息中一律使用掩码形式（如 `138****0000`），不得回显完整号码。
5. **结果脱敏**：`results.jsonl`/`details.csv`/`report.md` 不得包含凭据或未脱敏 PII；如原始响应包含敏感字段，运行器必须在落盘前脱敏，且脱敏不得改变判分所依赖的字段。
6. **自动校验**：`verify_ac_mem_cases.py` 必须检查：每行合法 JSON、ID 唯一、`provenance` 合法、无密钥/PII 模式、`slotTruth` 与 `expected` 完整、六类最低条数、长会话条数、`conflict` 存在性；任一不满足即非零退出。

## 8. 可复跑命令（实现阶段接口契约）

> 以下脚本与 fixture 在实现阶段落地；本规格阶段不创建它们。实现 PR 必须保持这些命令的语义与参数口径不变；如确需调整，先更新本规格并重新评审。

### 8.1 结构/脱敏/覆盖校验（0 token，不发聊天请求）

```powershell
python scripts/verify_ac_mem_cases.py --cases eval/ac-mem-1/cases.jsonl
```

### 8.2 基线（未改实现 HEAD 启动的网关）

```powershell
# 先算预算建议（0 token，不发请求）
python scripts/run_ac_mem_eval.py --cases eval/ac-mem-1/cases.jsonl --dry-run

python scripts/run_ac_mem_eval.py `
  --base http://127.0.0.1:8082 `
  --cases eval/ac-mem-1/cases.jsonl `
  --stage baseline `
  --out-dir eval/results/ac-mem-1-baseline `
  --include-llm `
  --llm-budget <N> `
  --concurrency 1 `
  --timeout 240
```

`<N>` 为覆盖全部用例全部轮次与工具循环的请求上限：`--dry-run` 按 `Σ 买家轮次 × (1 + max-tool-rounds)` 给出建议值，向上取整并经预算确认后填入；实际值必须写入 `meta.json`，且不得导致 `SKIP_BUDGET`。未加 `--include-llm` 时只做结构与变异自检，输出 `SKIP_NO_LLM`，**不是**基线。

运行前确认模型/profile 配置 `temperature=0`（若 provider 不支持则固定 `seed`）并写入 `meta.json`；基线 `IT_memory` 记为 0 并注明能力不存在。

### 8.3 改造后（同一 fixture 与模型/profile）

```powershell
python scripts/run_ac_mem_eval.py `
  --base http://127.0.0.1:8082 `
  --cases eval/ac-mem-1/cases.jsonl `
  --stage after `
  --out-dir eval/results/ac-mem-1-after `
  --include-llm `
  --llm-budget <N> `
  --concurrency 1 `
  --timeout 240 `
  --compare-to eval/results/ac-mem-1-baseline/meta.json
```

改造后使用与基线相同的 `temperature=0`（或同一固定 `seed`）；`IT_memory` 必须完整归集后再进入下一用例。

### 8.4 判分器要求

- 所有 `requiredFacts`/`forbiddenFacts`/`slotTruth`/工具/状态/可见性/审计断言均为确定性本地逻辑，0 token。
- 不得用 LLM 当判官；不得把 `estimatedPromptTokens` 当输入 Token；不得把 `IT_total` 当主比较口径；必须分别输出 `IT_chat` 与 `IT_memory`。
- 任何 HTTP 不可达、429、超时记为 `SKIP_ENV`（或明确的环境跳过），不得记为通过；运行器退出码与报告必须区分 `PASS`、`FAIL`、`SKIP_*`。
- 运行器不得自动修改 fixture、阈值、gold 或分母；也不得自动重试掩盖失败（可对 429 做有上限的等待重试并记录，重试请求的 token 仍计入该用例）。

## 9. 阶段验收、评审门与禁止项

### 9.1 本规格阶段（当前 PR）

- 只允许新增 `plans/ac-mem-1-eval-set-spec.md`。
- 验证：

```powershell
git diff --check
git status --short
```

- 验收：`git diff --check` 通过；`git status --short` 只显示该新增文件（提交后为空）；未改代码、测试、README/STATUS、状态机、审批配置、CI。
- PR 标题含 `AC-MEM-1 eval spec`，正文含「未经 Shing 批准不合并」；不合并、不部署。

### 9.2 后续实现阶段（供评审确认，不在本 PR 执行）

1. 评测集 ≥30 条（建议 36+），六类最低覆盖满足，≥5 条 `turnCount >= 20` 长会话（含 ≥1 条涉资长会话）；补充标签 `long_tool_result` ≥2 条、`summary_fallback` ≥1 条。
2. 每条用例具备 ID、轮次、`slotTruth`、`expected`、分类标签、`provenance`。
3. 三项指标有精确定义、0-token 判分、一键复跑命令与逐用例明细。
4. 基线在未改实现 HEAD 实跑并填入对照表，三项指标均有基线（输入 Token 主口径为 `IT_chat`，基线 `IT_memory=0` 注明能力不存在）；after 使用同一 fixture/模型/参数（`temperature=0` 或同一固定 `seed`）。
5. fixture 与结果无真实运营数据、无凭据、无未脱敏 PII。
6. 独立验证由新的 Codex 会话执行，Verifier 亲自重跑命令；实现方不自宣通过；Claude c 仅做汇总签收。

### 9.3 禁止项

- 不得改/删/弱化既有断言、阈值、gold 或分母来让结果变绿；不得跳测试不记录。
- 不得把 `SKIP_*`、`N/A_BASELINE`、估算 token 或模型自评当通过/基线。
- 不得用改造后代码生成「基线」，不得从历史结果倒推基线。
- 不得把摘要或记忆内容暴露给买家，不得让摘要绕过审批、租户隔离或自动发送边界。
- 不得把 fixture 中的合成数字宣称为真实运营数据。

## 10. 待评审确认（Ai engineer）

1. 六个必含类别的最低条数（6×6=36）、补充标签最低条数（`long_tool_result` ≥2、`summary_fallback` ≥1）与 holdout 比例是否接受。
2. 摘要读取/删除的端点与审计事件名（本规格只冻结行为与断言；端点/事件命名需在实现 ADR/PR 中冻结，基线探测按能力探测处理）。
3. 摘要异步生成时的 token 归集方式：按 `conversationId` 归集并拆分 `IT_chat`/`IT_memory` 的后台计数接口形态。
4. 验收阈值（三项指标各自的目标值与可接受回退）在实现 plan 中冻结；本规格不预设。
5. 基线与 after 的模型/profile/`promptVersion` 与 `temperature=0`（或固定 `seed`）取值（需与 `docs/EVIDENCE.md` 的活体证据口径一致，不得用 0-token 桩冒充活体证据）。

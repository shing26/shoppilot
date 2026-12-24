# AC-COPILOT-1 冻结契约：坐席 Copilot 推荐回复

> **状态：契约已冻结（2026-12-24 HKT）**。决策单一源：Coder item 266（Shing 2026-12-24 02:49 CST 批准小改造第二批契约的 AC-COPILOT-1 部分）；run `run_088ba40a903a`。
> **基线 HEAD**：`c9579bfe6ea32b56470a065a8ebae72e0154b354`（分支 `shing26/ac-copilot-1`，worktree `D:/orca/workspaces/ShopPilot/ac-copilot-1`；PR #39 Aftercare 视觉对齐合并后的 main）。基线采集与改造后对照必须绑定实际 `git rev-parse HEAD` 与 `git status --short`。
> **独立验收**：实现方不自宣验收通过；最终由新的 Codex 会话（Verifier）亲自重跑全部 Verification commands，Claude c 只做汇总签收。PR 正文标注「未呈 Shing 批准不合并、不部署」，不合并、不部署。

## 0. 修订记录（实现期，未改验收判据）

- 2026-12-24：配置改为独立 `copilot/CopilotProperties`（`shoppilot.copilot.*`），`GatewayProperties.Agent` 保持 HEAD 的 4 组件不变。前序尝试给 `Agent` 加第 5 组件与兼容构造器，实测导致 Spring Boot 记录绑定把 `shoppilot.agent` 绑成 null、`ConfigValidationTest` 失败；独立配置类同时避免改动顶层 record 的既有 14 参构造兼容面。
- 2026-12-24：新增 8 条单测使 JVM 计数从 1161 tests / 199 suites 变为 1169 tests / 201 suites；为满足 `scripts/gen_status.py --check` 与 `scripts/verify_doc_truth.py`，仅机械同步 `docs/STATUS.md`（脚本生成）、`README.md` 与 `docs/TUNING_PLAN.md` 的测试数锚点，不改任何判据、阈值、gold 或分母。实现期发现并修复：Copilot 草稿在 `CompletableFuture` 公共池线程内调用订单工具时丢失 `TenantContext`，已在异步任务内传播并在 `finally` 清理，同时补单测断言。

## 1. 目标与非目标

目标：坐席接管渠道会话时，在不改变任何自动发送/审批闸/状态机语义的前提下，提供「会话摘要（复用 AC-MEM-1 `ConversationMemoryService`）+ 推荐回复草稿 + 带出处的引用依据」；草稿只进坐席编辑框，永不自动发送；采纳/修改/拒绝三路径按现有审计口径脱敏留痕并可按 `action` 统计；模型不可用或超时可配置地降级为无草稿+降级原因，不阻塞接管；租户隔离，买家侧不可见。

非目标：不改状态机/`max-tool-rounds=4`/审批闸/自动回复主链；不做坐席绩效统计；不新增第三方依赖；不新增数据库迁移；不新增 ADR 原文或修改 `CONTEXT.md` 术语；不编造运营数据/指标；不改、不删、不弱化既有测试断言/阈值/gold/分母；不关 lint/typecheck；AC-KB-1 不在本任务范围；不合并、不部署。

## 2. Allowed paths（精确到文件/目录）

- 新模块（坐席 Copilot 草稿生成/引用/审计写入）：`shoppilot-gateway/src/main/java/com/shoppilot/gateway/copilot/**`；对应新增单测 `shoppilot-gateway/src/test/java/com/shoppilot/gateway/copilot/**`。
- 网关入口最小接线（只加向后兼容字段与端点，不改既有判定语义）：
  - `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChannelInboxController.java`（takeover 响应附 `copilot` 字段；reply 请求可选 `draftId` 与决策字段；新增拒绝端点；对跨租户返回 404）
  - `shoppilot-gateway/src/main/java/com/shoppilot/gateway/copilot/CopilotProperties.java`（独立 `@ConfigurationProperties(prefix = "shoppilot.copilot")`，不改 `shoppilot.agent` 既有 4 组件记录）、`shoppilot-gateway/src/main/resources/application.yml`（仅新增 `shoppilot.copilot.*` 字面默认配置项，不改任何既有默认值；不新增 `SHOPPILOT_*` 占位符以遵守 `ConfigValidationTest` 白名单）
- 审计常量（只加常量，不改既有值）：`shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java`。
- 坐席工作台：`frontend-workspace/src/api.ts`、`frontend-workspace/src/App.vue`、`frontend-workspace/src/components/ConversationsView.vue`、新增 `frontend-workspace/src/components/ConversationsView.copilot.test.ts`；重建产物 `shoppilot-gateway/src/main/resources/static/workspace/**`（必须与源码同 commit）。
- 文档与证据：`docs/EVIDENCE.md`（登记新增证据位置与边界）、`eval/results/ac-copilot-1-demo/**`（演示脚本输出、截图/日志、审计核查，不含回复正文/摘要原文/PII）。
- 契约修订同步（仅计数锚点，按脚本生成/比对）：`docs/STATUS.md`、`README.md`、`docs/TUNING_PLAN.md`。

明确不在 Allowed paths：既有测试文件（含 `ConversationsView.test.ts` / `ConversationsView.memory.test.ts`）、`ConversationMemoryService.java`、`HybridRetriever.java`、`BizMockClient.java`、`FeishuReplySender.java`、`AgentStateMachine.java`、`AuditController.java`、`CONTEXT.md`、`docs/adr/**` 原文、`docs/STATUS.md`、`docs/TUNING_PLAN.md`、`README.md`。

## 3. Acceptance criteria

1. **接管生成**：`POST /api/v1/support/ops/channel-conversations/{id}/takeover` 在既有 `conversation` / `noticeSent` 字段之外附加 `copilot` 对象；含 `summary`（来自 `ConversationMemoryService.getState(tenantId, customerId, conversationId)` 的 `summary`，不自造第二套摘要存储）、`slots`（来自同一 `MemoryState`）、`draft`（推荐回复草稿，可为空）、`draftId`（草稿标识，无草稿时为空串）、`citations`（引用依据列表）、`degraded`（布尔）、`degradedReason`（降级原因或空串）。生成失败/超时时接管仍 200，草稿为空、引用为空，`degraded=true` 且有明确降级原因；不得使用假草稿、不得编造事实或引用。
2. **引用依据与事实边界**：每条政策引用带 `kind=POLICY`、`ruleId`、`heading`（标题/章节路径）、`doc`（来源文档）、`source=HybridRetriever`；每条订单事实引用带 `kind=ORDER_FACT`、`orderNo`、`field`、`value`、`source=queryOrderDetail`。引用仅来自 `HybridRetriever.retrieve(...)` 与 `BizMockClient.call(ToolName.QUERY_ORDER_DETAIL, ...)`（经租户上下文）；检索或订单查询失败/无匹配时不产出对应引用，也不在草稿中编造政策/事实。草稿文本禁止泄露内部工具名/参数名（沿用 `AnswerEgressGuard.sanitize` 口径）。
3. **草稿只进坐席编辑框**：`ConversationsView.vue` 接管成功后把 `copilot.draft` 填入 `reply` 模型（可编辑、不自动发送），展示摘要、槽位与引用依据；降级时 UI 明确「暂无推荐/建议」，拒绝动作在坐席编辑区可见。后端 `takeover` 与草稿生成路径不得调用 `FeishuReplySender` 或任何对外发送；仅人工 `reply` 动作发送；负向用例验证 `replySender.send(...)` 在接管路径零调用。
4. **审计三路径与采纳率**：`AuditActions` 新增 `COPILOT_DRAFT_ADOPTED` / `COPILOT_DRAFT_MODIFIED` / `COPILOT_DRAFT_REJECTED`；reply 请求可选带 `draftId` 与 `draftText`（后端仅用二者判等：未改直接发送=采纳，编辑后发送=修改；不记正文）；新增 `POST .../channel-conversations/{id}/reject-draft` 显式拒绝并记 `COPILOT_DRAFT_REJECTED`。审计经既有 `POST /api/audit` 写入，字段只含 `tenant`/`conversationId`/`actor`/`draftId`/`decision`/时间/引用计数等，不记回复正文、摘要原文、手机号/地址等 PII；可按 `action` 统计采纳率。
5. **降级可配置**：`shoppilot.copilot.timeout`（`Duration`，默认 3s）、`shoppilot.copilot.enabled`（默认 true）控制草稿生成；超时/模型不可用/检索或订单工具异常均降级为无草稿+原因，不阻塞接管、不写假审计决策。
6. **隔离与边界**：`tenantId` 与 `actor` 一律取自 `TenantContext`；他租户会话在接管/草稿读取/拒绝/reply 均返回 404（与 `ChannelInboxController` 既有口径一致）；`/api/v1/support/ops/**` 行走 `OpsAuthorizationInterceptor`，买家侧 403，买家侧响应/视图不出现摘要、草稿、引用。
7. **单测与全量**：新增模块有定向单测（含三路径审计、自动发送不存在负向用例、跨租户隔离、降级、引用出处）；全量 `.\mvnw.cmd -B -ntp verify` 通过；前端 `npm ci --no-fund --no-audit`、`npm run typecheck`、`npm run build`、`npm test` 通过；`static/workspace` 与源码同 commit；`git diff --check` 为空；`scripts/check_doc_links.py`、`scripts/gen_status.py --check`、`scripts/verify_doc_truth.py` 与 `scripts/check-ps-syntax.ps1`（若改动 PS 脚本）通过。
8. **演示与证据**：种子会话端到端演示（接管→草稿+引用→人工编辑发送→审计核查）日志/截图与三路径审计用例、自动发送不存在负向用例、跨租户隔离用例落 `eval/results/ac-copilot-1-demo/`，并登记 `docs/EVIDENCE.md`；若环境阻断如实记录缺口与复现命令，不编造结果。

## 4. Verification commands（实现方亲自重跑，Verifier 独立复跑）

```powershell
git rev-parse HEAD
git status --short
git diff --check
.\mvnw.cmd -B -ntp verify
python scripts/check_doc_links.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
cd frontend-workspace; npm ci --no-fund --no-audit; npm run typecheck; npm run build; npm test
git diff --exit-code -- shoppilot-gateway/src/main/resources/static/workspace
```

种子会话端到端演示与审计核查命令与输出保存至 `eval/results/ac-copilot-1-demo/`。

## 5. Forbidden

1. 不改状态机、`max-tool-rounds=4`、审批规则、熔断与自动发送/自动审批边界；`autoApprovalAllowed` / `autoSendAllowed` 恒为 false。
2. 不引入新依赖、不添加数据库迁移、不向仓库写凭据/口令/令牌；不自造第二套摘要存储或政策源。
3. 不改/删/弱化既有测试断言、阈值、gold、分母、lint/typecheck、CI 配置；不改既有 ADR 原文与 `CONTEXT.md` 术语。
4. 不把实现方自评当验收通过；不编造运营数据或演示结果；`SKIP_*` 与阻断如实登记。
5. 不合并、不部署；证据包呈 Shing，批准记入 item 后才合并；只合并，不部署。

## 6. 签收门

证据包（HEAD SHA、`git status --short`、逐条验证命令原始输出、演示日志/截图、审计三路径与隔离用例）呈 Shing；批准记入 item 266 后才允许合并；**只合并，不部署**。独立 Verifier 由协调者另派新 Codex 会话，实现方不自宣验收通过。

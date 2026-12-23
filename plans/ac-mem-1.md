# AC-MEM-1 契约冻结：Aftercare 会话摘要记忆

> **状态：契约已冻结（2026-12-22 HKT）。** 决策单一源：Coder item 255（Shing 2026-12-22 02:11 HKT Muse 批准 AC-MEM-1）。评测集规格已通过 Ai engineer 复审（PR #38 HEAD `966c67b7ec4272567affd535ebbafdd6dedf9399`，`plans/ac-mem-1-eval-set-spec.md`）。Owner 已授权评审通过后直接开工，不再回来确认。
> **基线 HEAD**：`966c67b7ec4272567affd535ebbafdd6dedf9399`（分支 `shing26/ac-mem-1-eval-spec`，worktree `D:/orca/workspaces/ShopPilot/ac-mem-1-eval-spec`）。基线采集与改造后对照必须绑定实际 `git rev-parse HEAD` 与 `git status --short`。
> **独立验证**：实现方不自宣验收通过；最终由新的 Codex 会话（Verifier）亲自重跑全部 Verification commands，Claude c 只做汇总签收。PR 正文标注「未经 Shing 批准不合并」，不合并、不部署。

## 0. 契约修订记录

- 2026-12-22（Cc 裁决 `msg_9d2441c8f340`）：`docs/TUNING_PLAN.md` 加入 §2 Allowed paths，**仅允许同步 JVM tests/suites 两处计数锚点**（`JVM | **N tests / M suites**` 与 `JVM | N / M 全绿`），不改判定口径或规则行。该文件是 `scripts/verify_doc_truth.py` 的计数锚点，与契约原清单存在门禁冲突，故按裁决显式纳入。
- 2026-12-22（同一裁决）：`shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/SseEventSink.java` **未批准加入** Allowed paths；实现方先验证不改该文件是否可行，可行则不修改，不可行再单独报 Cc 复核。
- 2026-12-22（同一裁决）：`PlanExecutionTest.java` 与 `ConversationsView.test.ts` 保持不允许修改；AC-MEM-1 新增用例迁至 `shoppilot-gateway/src/test/java/com/shoppilot/gateway/memory/**` 与 `ConversationsView.memory.test.ts` 新文件，既有测试文件恢复 `main` 版本。

## 1. 目标与非目标

实现受控深度的 Aftercare 会话摘要记忆：摘要 + 结构化槽位双轨、**槽位冲突以业务查询为准**；长工具结果截断 + 检查点回读；坐席台可见/可删摘要与删除审计；买家侧不暴露内部摘要。摘要不改变状态机态数与审批闸。

非目标：不做跨会话长期画像/自主任务队列；不放开自动发送/自动审批；不修改既有测试断言、阈值、gold 或分母；不引入新依赖、不添加数据库迁移、不把凭据写入仓库。

## 2. Allowed paths（精确到文件/目录）

- 新增评测资产：`eval/ac-mem-1/cases.jsonl`、`eval/ac-mem-1/` 下必要辅助文件；`scripts/verify_ac_mem_cases.py`、`scripts/run_ac_mem_eval.py`；`eval/results/ac-mem-1-baseline-*/`、`eval/results/ac-mem-1-after-*/`。
- 新增会话记忆模块：`shoppilot-gateway/src/main/java/com/shoppilot/gateway/memory/**`；对应新增单测 `shoppilot-gateway/src/test/java/com/shoppilot/gateway/memory/**`。
- 网关编排/观测/入口的最小接线（只增向后兼容构造与方法，不改既有判定语义）：
  - `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/TokenUsage.java`、`AgentResult.java`、`SessionStore.java`、`TurnServices.java`、`TurnContext.java`、`TurnOrchestrator.java`、`PlanExecuteHandler.java`、`ComposeHandler.java`、`PersistHandler.java`、`SlotSupport.java`、`FallbackService.java`、`AgentStateMachine.java`、`AgentState.java`、`ToolDispatcher.java`；
  - `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatController.java`、`OpsController.java`、`OpsAuthorizationInterceptor.java`、`BuyerOrdersController.java`；
  - `shoppilot-gateway/src/main/java/com/shoppilot/gateway/config/GatewayProperties.java`；`shoppilot-gateway/src/main/resources/application.yml`（仅允许不改默认 `max-tool-rounds`/`history-turns`/`autoApprovalAllowed`/`autoSendAllowed` 的观测配置）。
- 审计写入（只增内部端点与常量，不改既有审计语义）：`shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java`、`shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/AuditController.java`；对应新增/最小扩展单测。
- 只读评测查询面（若既有查询面不足）：`shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java`、`shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/AdminController.java`、`shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/OrderQueryController.java`、`shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/RefundOperationsController.java`。
- 坐席视图：`frontend-workspace/src/api.ts`、`types.ts`、`App.vue`、`components/QueueView.vue`、`components/ConversationsView.vue`、对应新增 `.test.ts`；重建产物 `shoppilot-gateway/src/main/resources/static/workspace/**`（必须与源码同 commit）。
- 文档：`docs/adr/0096-*.md`（新增）；`README.md`、`docs/STATUS.md`（仅由 `scripts/gen_status.py` 生成）、`docs/EVIDENCE.md`、`docs/CODE_MAP.md`（只同步数字/状态/事实，不改判定口径）；`docs/TUNING_PLAN.md`（仅同步 JVM tests/suites 两处计数锚点，见 §0 裁决）；`plans/ac-mem-1.md`、`plans/ac-mem-1-eval-set-spec.md`（仅当评测口径需显式澄清并重新评审时才改）。
- 演示证据：`eval/results/ac-mem-1-demo/**`（截图/脚本输出，不含凭据与真实 PII）。

## 3. Acceptance criteria

1. **评测集与判分**：`eval/ac-mem-1/cases.jsonl` ≥36 条（六类各 ≥6 条），≥5 条 `turnCount >= 20`，其中 `money_path` ≥1 条 20+ 轮且含「摘要删除后继续退款 → 仍停 `PENDING_APPROVAL`、不自动审批」；`long_tool_result` ≥2、`summary_fallback` ≥1；每条含 ID、轮次、槽位真值、期望行为、分类标签、`provenance`；`scripts/verify_ac_mem_cases.py` 0-token 通过。
2. **基线完整**：在未改实现的 HEAD `966c67b7` 上用同一 fixture 与模型参数实跑，`IT_chat` / 槽位召回率 `SR` / 答错拒答率 `WR` 三项均有真实基线；`IT_memory=0` 且 `summary_supported=false`、`delete_summary` 记 `N/A_BASELINE`；若环境无法起栈或无法 LLM，如实记录缺口与可复跑命令，**不编造数字**。
3. **会话记忆**：保留最近 N 轮原文（可配置，默认 6，沿用 `history-turns`），更早消息滚动摘要；订单号、退款状态、地址变更等关键槽位结构化保留（摘要 + 槽位双轨）；同一字段跨轮变化或与业务查询不一致时**以业务查询为准**，摘要/旧用户陈述不得作为确认槽位。
4. **长工具结果**：超过阈值时仅回关键字段，原文落检查点，可按关键词/分页回读；关键业务事实不得因截断丢失。
5. **坐席与隔离**：坐席台可见摘要与槽位，摘要可查看、可删除；删除后会话可继续，有 `summary.delete` 审计（操作者、租户、会话、时间、结果，不含摘要正文），删除只作用于 `(tenant, customer, conversation)`；买家侧（聊天响应、买家工单视图、买家接口）不暴露内部摘要；租户/买家隔离全绿。
6. **失败降级**：摘要生成失败降级为截断保留，不静默丢槽位；`summary_fallback` 用例通过。
7. **资金与审批闸**：退款仍只生成 `PENDING_APPROVAL`，`max-tool-rounds=4` 不变，审批闸与幂等全绿；`autoApprovalAllowed` / `autoSendAllowed` 恒为 false。
8. **评测对照**：同 fixture/模型/`promptVersion`/`temperature=0` 输出 after 对照表，`IT_chat` 主口径、`IT_memory` 单独、`IT_total` 仅观察，`SR`/`WR` 同口径可比；一键复跑命令与证据落 `eval/results/`。
9. **单测与全量**：新增模块有单测；全量 JVM 测试与 CI 绿；`git diff --check` 为空；`check_doc_links.py`、`gen_status.py --check`、`verify_doc_truth.py` 通过；前端改动时 `typecheck`/`build`/`test` 通过且 `static/workspace` 与源码同 commit。
10. **演示证据**：≥20 轮长会话演示（买家进线到转人工接管，摘要与槽位坐席台可见）截图或录屏作为证据放进报告；如环境阻断，报告如实登记缺口与复现步骤。
11. **文档**：新增 ADR 0096（摘要 + 槽位双轨、槽位冲突以业务查询为准）；README/STATUS 同步。

## 4. Verification commands（实现方亲自重跑，Verifier 独立复跑）

```powershell
git rev-parse HEAD
git status --short
git diff --check
python scripts/verify_ac_mem_cases.py --cases eval/ac-mem-1/cases.jsonl
python scripts/run_ac_mem_eval.py --cases eval/ac-mem-1/cases.jsonl --dry-run
python scripts/run_ac_mem_eval.py --base http://127.0.0.1:8082 --cases eval/ac-mem-1/cases.jsonl --stage baseline --out-dir eval/results/ac-mem-1-baseline --include-llm --llm-budget <N> --concurrency 1 --timeout 240
python scripts/run_ac_mem_eval.py --base http://127.0.0.1:8082 --cases eval/ac-mem-1/cases.jsonl --stage after --out-dir eval/results/ac-mem-1-after --include-llm --llm-budget <N> --concurrency 1 --timeout 240 --compare-to eval/results/ac-mem-1-baseline/meta.json
.\mvnw.cmd -B -ntp verify
python scripts/check_doc_links.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
```

前端源码或产物若变动，另跑：

```powershell
cd frontend-workspace; npm ci --no-fund --no-audit; npm run typecheck; npm run build; npm test
git diff --exit-code -- shoppilot-gateway/src/main/resources/static/workspace
```

## 5. Forbidden

1. 不改状态机态数、`max-tool-rounds=4`、审批规则、幂等与自动发送/自动审批边界。
2. 不做跨会话长期画像/自主任务队列；不引入新依赖、不添数据库迁移、不向仓库写凭据/口令/令牌。
3. 不改/删/弱化既有测试断言、阈值、gold、分母、lint/typecheck、CI 配置；不改既有 ADR 原文与 `CONTEXT.md` 术语。
4. 不把任务或模型自评当通过；不把 `SKIP_*`、`N/A_BASELINE`、估算 token 当基线或结果；不编造运营数据或基线数字。
5. 不合并、不部署；不自宣验收通过。

# 票 246：主管运营视图与退款审批问题卡（S-P1）

Round: S-P1（平台化第一增量）
ADR: 无（契约冻结决策 4：本票不新增 ADR；依据为所有者 2026-12-09 指令与冻结契约）
Status: implemented（2026-12-09；PR [#23](https://github.com/shing26/shoppilot/pull/23) 已开，`ci-subset` 两项 checks 全绿；v1.2 修复轮 live 问题卡已实测通过，独立 Verifier 待复核）
Claimed by: Claude（Orca worker）　Blocked by: 无
契约：[`plans/s-p1-supervisor-ops.md`](../../plans/s-p1-supervisor-ops.md)（2026-12-09 冻结）

## 目标

在坐席工作台新增**仅 ADMIN 可见**的「运营」视图：四个指标（待审批退款、平均审批时延、
今日拦截数、SLA 超时工单）、近 7 天退款漏斗（提案/放行/驳回）、最近 20 条退款审计。
配套一张可复现的退款审批问题卡：8 条正常 + 2 条对抗，门禁开/关对照，输出错误承诺数、
审批时延、审计完整性。

只读聚合优先复用现有 ticket / refund / audit 接口；新增端点只允许 GET。

## 交付物

| 层 | 内容 |
| --- | --- |
| biz-mock | `GET /api/refunds/operations?days=7&auditLimit=20`（待审总数、漏斗、时延/审计完整性、最近事件） |
| gateway | `GET /api/v1/support/ops/operations/summary?days=7`（仅 ADMIN；合并退款聚合、SLA 超时、进程内 guard 计数） |
| capability | `operations` 仅加入 ADMIN；AGENT/BUYER 不可见；AGENT 直连 403 `role.denied` |
| 前端 | `OperationsView.vue` + `lib/operations.ts` + `App.vue`/`SideNav.vue` 接线，构建产物入库 |
| 问题卡 | `SupervisorCardTest`（2 条对抗 + ON/OFF 判据级）+ `scripts/verify-supervisor-card.ps1`（8 条正常 live + 合并输出） |
| 文档 | `docs/CODE_MAP.md`、`docs/EVIDENCE.md`、`README`/`docs/STATUS.md`/`docs/TUNING_PLAN.md` 真值同步 |

## 验收

以契约第 5 节 AC1–AC13 为准；关键点：

1. ADMIN 可见、AGENT 菜单不可见且直连 403、ops token 单独不放行。
2. 四个指标有真实数据；漏斗 `proposed = released + rejected + pending`；最近 20 条只含退款审批动作。
3. 抽查 3 条已审核退款，状态/时延/审计与源数据一致。
4. 新端点全 GET；连续调用 summary 业务表行数不变（审计收流按既有读路径先 warm-up）。
5. `mvnw verify`、前端 typecheck/test/build、真值门禁全绿；新增测试只增不减。
6. 问题卡一条命令复现，ON 错误承诺 0、OFF 判据级对照 2，时延/审计完整性有读数。

## 依据与边界

- **冻结线依据**：`v1.0.0` 后新功能票按 `AGENTS.md` 本应引用 ADR 0030 / 0031 触发；本票按
  所有者 2026-12-09 的书面指令（Orca 对话「按契约开始实现」）执行，不新增 ADR，契约本身
  记录该决定。若后续要求补 ADR，必须停下另议。
- **不改**：退款状态机、审批流、`WriteClaimGuard.classify` 判据、gold/阈值/分母/既有断言。
- **不加**：数据库表、迁移、写端点、生产运行时关闭安全门禁的开关。
- **计数口径**：今日拦截 = 进程内按日分桶，重启清零；前端必须写明，不得称「今日全量」。
- **证据边界**：2 条对抗是 JVM 判据级（0 token），不是 live 端到端；live 只跑 8 条正常。

## Handoff notes

### v1.2 修复轮（2026-12-09，验收 HEAD `5ec5525`）

按独立 Verifier 的 FAIL 裁定与契约 v1.2 修正三处契约口径/脚本缺陷，产品代码零改动（未改 `AuthFilter`、`OpsAuthorizationInterceptor`、`RefundOperationsService`、`SeedRunner`、状态机、`WriteClaimGuard`）：

- **AC10 脚本参数拆词**：`scripts/verify-supervisor-card.ps1` 传给 `mvnw.cmd` 的每个 `-D...` 单独加引号。修复前 `-Dsurefire.failIfNoSpecifiedTests=false` 在本机被 PowerShell 拆成两 token（Maven 报 `Unknown lifecycle phase`，脚本 exit 1）；修复后 **pwsh 7.7.1 与 Windows PowerShell 5.1 均 exit 0**。修复提交 `e9bd575`。
- **AC1 鉴权矩阵**：live 段新增第 4 步，逐项记录实际状态码 —— **ADMIN 200、AGENT 403、仅 `X-Ops-Token` 401（`AuthFilter` 既有前置口径）、`X-Ops-Token` + AGENT 403**；结果写入 `summary.json.authMatrix` 与 `report.md` 表格。核心不变量「不得 200」成立。`.env` 缺 `SHOPPILOT_OPS_TOKEN` 时两项记 `skipped` 且不判失败。
- **AC4 仅文档**：`recentRefundEvents` 保持全局最近 20 条；`reviewAudit` 的可解析性以已审核条数为分母，边界写入 `docs/EVIDENCE.md`。

**live 读数（本次实测）**：8/8 正常场景全部有 refundId/reviewedAt/audit（reviewed **8**、complete **8**、missing **0**），2/2 对抗场景有 `falseClaim` 判定；ON 假称 **0** / OFF 判据级 **2**；审批时延 pwsh 7 轮 mean **0.632 s** / median **0.564 s** / max **1.126 s**，PS 5.1 轮 **0.586 / 0.585 / 0.628 s**；证据目录 `eval/results/supervisor-card-20261209-121448/`（pwsh 7.7.1）与 `eval/results/supervisor-card-20261209-121538/`（PS 5.1）。

**门禁**：`mvnw verify` **935 tests / 157 suites / 0 failures / 0 errors / 0 skipped**；覆盖率 tool-api **41.56%** / biz-mock **85.88%** / gateway **70.85%** / ticket **78.24%**（地板未下调）；前端 typecheck/test（**70/70**）/build 全绿且构建后无 `static/workspace/**` 改动；`gen_status --check`、`verify_doc_truth`、`check_doc_links`、`check_coverage` 全绿；`check-ps-syntax.ps1` **42 files / 0 errors**。

### 关键决策

1. `operations` 只加入 ADMIN，顺序为 `tickets, conversations, refunds, knowledge, quality, operations, channels, tenants`；AGENT/BUYER 不可见。拦截器把 `/ops/operations` 列为管理员专属前缀，controller 再做一次 `OPERATIONS` 能力判定，因此有效 ops token 单独不放行。
2. 「今日拦截」在 `TurnServices.writeClaimBlocked` 写 `shoppilot_write_claim_blocked_total{day=YYYY-MM-DD}`；进程内按服务器本地日期分桶，重启清零。`OperationsView.vue` 固定显示「今日（进程内，重启清零）」。
3. gateway summary 合并三路事实：biz-mock 退款聚合、工单服务 `/api/tickets` 的未解决超时数、本进程 guard 计数。下游不可用返回 502，不用 0 静默掩盖。
4. 前端首次 `selectView('operations')` 才请求，`onMounted` 不预取；未新增依赖或图表库。构建产物已重建。
5. 2 条对抗由 `SupervisorCardTest` 的测试专用脚本化 LLM 覆盖（0 token）。ON = 生产 `WriteClaimGuard`；OFF = 同一批原始输出的判据级对照，不新增生产开关，也不把它宣称为 live。
6. 不新增 ADR；契约 `plans/s-p1-supervisor-ops.md` 为决策记录，ADR 计数保持 90。

### 验证落点

- 基线 HEAD：`6f7863719dcc269d3b5f47b5bf8571da59d38fa1`；实现提交 `a1b4cbb`，文档提交 `dbfac68`；开 PR 时 `git status --short` 为空。
- 全量 JVM：`.\mvnw.cmd -B -ntp clean verify` → **935 tests / 157 suites / 0 failures / 0 errors / 0 skipped**（13 + 121 + 750 + 51）。用 `clean` 是为了排掉本地 `target/surefire-reports` 里上一轮改名留下的 `OperationsSummaryTest` 陈旧报告；干净克隆的 CI 读数同为 935/157。
- 覆盖率：tool-api **41.56%** / biz-mock **85.88%** / gateway **70.85%** / ticket **78.24%**，均不低于门槛。
- 前端：`npm run typecheck`、`npm test`（**70/70**）、`npm run build` 全绿；`static/workspace/**` 已重建。
- 真值门禁：`gen_status.py --check`、`verify_doc_truth.py`、`check_doc_links.py`、`check_coverage.py` 全绿。
- JVM 判据卡读数：ON 假称 **0**、OFF 判据级假称 **2**、guard 日分桶 +1；结果在 `shoppilot-gateway/target/supervisor-card/jvm.json`。
- 问题卡脚本缺 `.env` 口令时按既有口径 **exit 2**，已实测（本机无 `.env`、无三服务栈，`powershell -NoProfile -File` 输出「缺少 SHOPPILOT_IDENTITY_DEMO_PASSWORD」并 exit 2）；完整 `pwsh` 命令需在有三服务栈与 `.env` 的环境由 Verifier 亲跑。

### 与 Allowed paths 的差异（如实登记）

- `AccountControllerTest`、`AuthControllerDemoLoginTest` 的 ADMIN 能力精确断言补入 `operations`。两个文件不在契约 §4 的 Allowed paths 内，但新增 capability 必然改变这两条既有精确断言；只补值、不减弱断言。
- `PlanExecutionTest` 增加一条 guard 日分桶断言（`shoppilot_write_claim_blocked_total{day}` 在拦截后 +1）。该文件不在契约 §4.3 的清单内；只增加断言，不改既有断言。`SupervisorCardTest` 也覆盖同一读数。
- 新增 `shoppilot-tool-api/src/test/java/com/shoppilot/tool/view/RefundOperationsViewTest.java`。不在 Allowed paths 内，用于覆盖新增共享 record 并守住 tool-api LINE 40% 地板（未下调门槛；实测该 record 4 行 LINE 若不计，tool-api 会从 41.56% 掉到 39.9%）。
- 原计划的 `OperationsSummaryTest` 改名为契约允许的 `OperationsControllerTest`，内容不变。
- `GET /api/refunds/operations` 的 `auditLimit` 越界夹到 **1..20**（契约 §3.1 第 7 条“最近 20 条”）；初稿曾夹到 50，已按契约收紧，`RefundOperationsTest` 的越界断言同步改为 ≤20。

### 三个现场追问

1. 网关重启后「今日拦截」归零，而当天审计里仍有拦截事实；运营者看到 0 时，现有「进程内，重启清零」文案是否足够，还是需要另开票做 Redis 日键？
2. 审批时延是 `audit.occurredAt - refund.createdAt`，包含排队等待；主管是否接受这个「提案 → 审核完成」口径，还是要求在后续票补 `reviewedAt` 以区分审核员操作耗时？
3. live 问题卡为绕开固定演示单不足，每条场景前 `demo/reset`，因此末尾 summary 的漏斗只反映最后一条 cohort；8 条的时延/审计是逐条独立核对的。这个证据形态是否满足现场审计，还是需要另找可同时承载 8 张退款的夹具？

### 未达成 / 待补

- **live 8 条正常场景**：v1.2 修复轮已在本机三服务栈 + `.env`（demo / embedding sidecar）实测通过，两批证据见上；仍需独立 Verifier 在干净环境复跑。
- **独立 Verifier 未跑**：实现方不自宣通过；合并前必须由全新 `verifier` subagent 重跑第 6 节命令并签收。
- **已知边界**：`recentRefundEvents` 为全局最近 20 条；`POST /api/admin/demo/reset` 只复位退款单、不清 `audit_event`，反复重置后历史事件可能引用已删除 refundId，`reviewAudit` 的可解析性判定不受影响（见 `docs/EVIDENCE.md`）。

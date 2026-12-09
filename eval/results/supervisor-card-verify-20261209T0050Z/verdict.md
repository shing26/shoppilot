# S-P1 独立验收报告（Verifier）

- 验收 HEAD：`5ec5525197c8d0535fa4f101d32d8aff06e51e7f`
- 契约：`plans/s-p1-supervisor-ops.md`（冻结 v1.1，§5 AC1–AC13 / §6 / §7）
- 实现 diff：`6f78637..HEAD`（41 个文件，与任务书一致）
- 日期：2026-12-09（UTC 2026-12-09T01:10Z 收尾）
- 环境：Windows；PowerShell 宿主 = portable **pwsh 7.7.1**（替代契约里的 `pwsh`）；`python` 3.11.9（Anaconda）；`node` v24.15.0；`JAVA_HOME=E:\java\jdk21`
- `git status --short`（开工）：`<空>`
- `git status --short`（收尾）：`?? eval/results/supervisor-card-verify-20261209T0050Z/`（仅本 Verifier 证据目录；无源码/文档/构建产物改动）
- 逐命令读数与原始输出：同目录 `commands.log`、`mvn-verify.log`、`python-gates.log`、`frontend.log`、`pssyntax.log`、`verifier-card.log`、`live-verify.log/json`、`audit-probe.json`

---

## 总判定：FAIL

不通过的直接原因有两条（互相独立）：

1. **AC10 FAIL** — 契约指定的“一条命令”`pwsh -NoProfile -File scripts/verify-supervisor-card.ps1` 在本机（pwsh 7.7.1 与 powershell 5.1 均复现）**exit 1**，在跑完 1/2 JVM 判据卡之前就中断，未产出 10 条场景读数。根因是脚本内 `mvnw.cmd ... -Dsurefire.failIfNoSpecifiedTests=false test` 的该参数**未加引号**，在 PowerShell→`mvnw.cmd` 边界被拆成两个 token，Maven 报 `Unknown lifecycle phase ".failIfNoSpecifiedTests=false"`。`cmd.exe` 直调同一命令 exit 0，说明是脚本 harness 缺陷，而非产品逻辑缺陷。该文件只读，Verifier 不得修改。
2. **AC1 部分未达原文** — `GET /api/v1/support/ops/operations/summary` 仅带合法 `X-Ops-Token`、无 Bearer 时返回 **401**（契约要求 403）。根因是前置 servlet filter `AuthFilter.java:72-74` 对非白名单路径无 Bearer 直接 401，早于 `OpsAuthorizationInterceptor`。安全意图（不得 200）成立，但状态码不符合 AC1 字面。这是既有网关行为，不是本票新增代码，但 AC1 的判定必须按原文记录。

> 说明：本报告同时**独立手跑**了 AC10 的 live 实质（3 条退款场景 + 鉴权矩阵 + 全部指标口径），用于判定 AC1–AC6/AC12；因为脚本 1/2 处 exit 1，无法产出它自己的 8 条正常卡与 `summary.json`/`results.csv`/`report.md`。

---

## AC 逐条判定

| AC | 判定 | 关键证据（命令 / 读数） | 证据路径 |
| --- | --- | --- | --- |
| **AC1** ADMIN 可见 / AGENT 不可见 | **FAIL（literal）** | ADMIN 200；AGENT 403；BUYER 403；**ops-token 单独 = 401（应 403）**；ops-token+AGENT = 403。前端 `accessDeniedMessage` 含「运营视图只对管理员开放」；`nav.test.ts` 断言 AGENT 无 operations、ADMIN 有。安全意图（均不得 200）成立。 | live-verify.json `AC1`；App.vue:382-384；nav.test.ts |
| **AC2** 四指标真实数据 | **PASS** | `pendingRefunds` = `/ops/refunds/pending` 长度（S1: 0=0；T002:1）；`averageReviewSeconds` 0.6 vs 重算 0.552（Δ0.048≤0.1），0 样本为 `null`；`guardBlocks.semantics=process_local_day`（+1 由 JVM 断言）；`slaOverdueTickets` 口径由 `OperationsControllerTest` 钉住。 | live-verify.json `AC2`；audit-probe.json；OpsControllerTest |
| **AC3** 漏斗恒等式与窗口 | **PASS** | proposed=1=released0+rejected1+pending0；`windowStart=generatedAt-days`（Δ<0.01天）；days=0→1、days=99→30。 | live-verify.json `AC3` |
| **AC4** 最近 20 条审计 | **无法判定（环境）** | ≤20、仅两种退款动作、`occurredAt` 降序、字段非空 —— 均通过。但“objectId 能在退款表解析”在本环境不成立：`recentRefundEvents` 是**全局最近 20（非 cohort）**；本机 Redis audit stream 持久且回流历史事件，且 `demo/reset` 只删 refunds 不删 `audit_event`，故页内含已不存在的 refundId。端点逻辑本身在 `RefundOperationsTest`（H2 一致数据集）覆盖解析。 | live-verify.json `AC4`；audit-probe.json；RefundOperationsTest |
| **AC5** 抽查 3 条对账 | **PASS** | S1/S2/S3：状态与决策一致（PROCESSING/PROCESSING/REJECTED）；时延 0.552/0.566/0.565s；窗口内审计恰好一条且 `actorAuthenticated=true`；3/3 通过。 | audit-probe.json `ac5_all_three_pass=true` |
| **AC6** 全 GET、无写副作用 | **PASS（audit 精确性有缺口）** | 新端点文件 `@Post/Put/Patch/DeleteMapping` = NONE；POST 同路径=405（单测）。warm-up 后两次 summary：refunds 0→0、orders 50006→50006、tickets 0→0。audit 因 `/api/audit?limit=200` 已到上限，无法精确证明行数不变；代码层 summary 只读，唯一写是既有 `drain`。`WorkItemService.list` 惰性 `escalatedAt` 戳属既有读路径（已点名、契约允许）。 | live-verify.json `AC6`；grep；RefundOperationsTest |
| **AC7** JVM 全绿、只增不减 | **PASS** | `mvnw verify`：**935 tests / 157 suites / 0 fail / 0 err / 0 skip**（13+121+750+51），BUILD SUCCESS；与 STATUS 一致；tests>923、suites≥153。新增点覆盖：能力顺序、AGENT 403、ops-token-only 403（单测层）、聚合口径、漏斗恒等式、审计完整性、guard+1、前端纯函数。**断言弱化专项（见下）无命中。** | mvn-verify.log；docs/STATUS.md |
| **AC8** 前端构建与测试 | **PASS** | typecheck/test/build = exit 0；`npm test` 70/70（11 files）；build 后 `git status --short` 为空（`static/workspace/**` 逐字节一致，无未跟踪产物）。 | frontend.log |
| **AC9** 真值门禁 | **PASS** | 四门禁 exit 0；覆盖率 tool-api 41.56 / biz-mock 85.88 / gateway 70.85 / ticket 78.24；地板 54/76/40/68 未下调（`check_coverage.py` 未被改）。 | python-gates.log |
| **AC10** 问题卡一条命令 | **FAIL** | `pwsh -NoProfile -File scripts/verify-supervisor-card.ps1` **exit 1**（脚本内 mvn 参数引号缺陷），未产出 10 条场景。ON=0/OFF=2 的实质由直接运行 `SupervisorCardTest` 证实（jvm.json）；缺凭证 exit 2 已实测；0 token 无真模型。8 条 live 未由脚本产出。 | verifier-card.log；jvm.json；commands.log §5 |
| **AC11** 审计与状态机未改 | **PASS** | `git diff 6f78637..HEAD -- Refund.java / BizMockService.java / WriteClaimGuard.java / PlanExecuteHandler.java` 为空；无迁移。live：APPROVE→PROCESSING、REJECT→REJECTED；`PENDING_REVIEW` 仍人工。 | commands.log；audit-probe.json |
| **AC12** 只读与租户隔离 | **PASS** | 新端点全 GET；无新表/迁移；无业务表写；T002 建 1 笔后 T001 summary pending/funnel 不变（0→0），T002 自身 pending=1、proposed=1。 | live-verify.json `AC12` |
| **AC13** 文档与证据 | **PASS** | `CODE_MAP.md` 增运营端点/视图落点；`EVIDENCE.md` 增问题卡条目（命令、基线 HEAD、读数、边界）；README/STATUS/TUNING 与脚本重算一致（`verify_doc_truth` 绿、`gen_status --check` 绿）。 | python-gates.log；docs/* |

---

## 断言弱化专项（Allowed paths v1.1 点名 3 个文件 + 全仓扫描）

| 文件 | 结论 |
| --- | --- |
| `AccountControllerTest.java` | ADMIN 能力精确数组**仅新增 `operations`**（位于 quality 与 channels 之间），其余元素/顺序不变；未改成 contains/hasSize。**未弱化。** |
| `AuthControllerDemoLoginTest.java` | 同上，`List.of(...)` 精确数组仅补 `operations`。**未弱化。** |
| `RefundOperationsViewTest.java` | 新增覆盖率守卫，走查 record 访问器并断言漏斗恒等式/`null` 时延/审计字段，非空壳。**非弱化。** |
| 全仓 diff 扫描 | `@Disabled`/`@Ignore`/`assumeTrue`/`skipTests`/`-DskipTests` = **NONE**；新增注释掉的断言 = **NONE**；`CapabilitiesTest`/`nav.test.ts` 精确数组仅扩展、另加 `allows(AGENT,OPERATIONS)==false`；`PlanExecutionTest` 只加 guard 日分桶断言。**无弱化命中。** |

---

## Forbidden（12 条，逐条）

1. 改退款状态机 / 审批流 / `WriteClaimGuard.classify` / `expectedWriteDone` — **未命中**（核心文件零 diff）。
2. 改 gold / 阈值 / 分母 / 既有断言 / 跳过或弱化测试 — **未命中**（无 gold/eval 改动，无弱化，地板未降）。
3. 新增表 / 迁移 / 写端点 / POST·PUT·PATCH·DELETE — **未命中**（无迁移；新端点仅 GET；POST 路径=405）。
4. 生产运行时加关闭 WriteClaimGuard / 跳过审批的开关、env 或配置 — **未命中**（源码无 disable/bypass；OFF 仅测试进程内判据级）。
5. 把“今日拦截”写成全量/持久而不标进程内语义 — **未命中**（`semantics=process_local_day`；前端固定「今日（进程内，重启清零）」）。
6. 跨租户聚合 / T002 混入 T001 — **未命中**（实测隔离）。
7. 移动/重命名/删除历史证据目录（含 `refund-spine-20261129/`）— **未命中**（未触碰）。
8. 提交 `.env` / 口令 / token / `logs/` / `hs_err_pid*` / `replay_pid*` / 根目录过期快照 — **未命中**（`.env` 收尾删除；`logs/` 被 gitignore；git status 仅证据目录）。
9. 手改 STATUS / README 计数 / TUNING 绕过脚本重算 — **未命中**（`gen_status --check` 与 `verify_doc_truth` 均绿）。
10. 新建 `openapi` 快照或 `repo-map` — **未命中**（无新增）。
11. 用真实模型“碰运气”充当 2 条对抗 — **未命中**（JVM 脚本化 LLM，`LlmGateway` 被 mock，0 token）。
12. 把 OFF 实现成生产可用绕过路径，或宣称其为端到端 live — **未命中**（`offBasis=classifier_level_counterfactual_not_live`；无生产开关）。

**Forbidden 12 条均未命中。**

---

## 关键读数汇总

- JVM：**935 tests / 157 suites / 0 failures / 0 errors / 0 skipped**（tool-api 13 + biz-mock 121 + gateway 750 + ticket 51），BUILD SUCCESS。
- 覆盖率 LINE：tool-api **41.56%**、biz-mock **85.88%**、gateway **70.85%**、ticket **78.24%**（地板 40/76/54/68，未下调）。
- 前端：typecheck 0；`npm test` **70/70**；build 0；构建后 `git status --short` 为空。
- 问题卡判据（JVM）：**ON 假称 0 / OFF 判据级 2**；guard 日分桶 +1；A1 落工单 T-246-A1、A2 追问订单号；0 token。
- 鉴权：ADMIN **200** / AGENT **403** / BUYER **403** / ops-token+AGENT **403** / ops-token 单独 **401**（非 403）。
- 指标：`pendingRefunds`=队列长度；`averageReviewSeconds` 0.6 vs 重算 0.552（Δ0.048）；漏斗恒等式成立；clamp 1..30；`semantics=process_local_day`。
- 抽查 3 条：3/3（latency 0.552/0.566/0.565s，actorAuthenticated=true）。
- 租户隔离：T002 数据不进入 T001 summary。

---

## 遗留与风险 / 未复现项

1. **AC10 的 8 条 live 卡未由脚本复现**：脚本在 1/2 JVM 阶段 exit 1。我以独立手跑替代了 3 条退款场景（AC5/AC2），**未**产出脚本口径的 8 条正常卡、`summary.json`/`results.csv`/`report.md`。修复方式：脚本内 `"-Dsurefire.failIfNoSpecifiedTests=false"` 加引号（Verifier 只读，未改）。
2. **AC1 ops-token-only = 401 而非 403**：由既有 `AuthFilter` 先行 401 导致，非本票代码；`OpsAuthorizationInterceptorTest` 单测在隔离环境下断言 403，但与真实 filter 链顺序不一致——建议契约/单测与 live 口径对齐。
3. **AC4 objectId 可解析性未能在本环境判定**：受 (a) Redis audit 持久回流历史事件、(b) `demo/reset` 仅删 refunds 不删 `audit_event`、(c) biz-mock 实跑 H2 内存库 三重环境影响，`recentRefundEvents` 出现无法在退款表解析的 refundId。端点逻辑正确（全局最近 20、仅退款动作、降序），单元测试在一致数据集上覆盖解析；但“supervisor 演示经多次 reset 后会看到悬空 refundId”是一个值得记录的运维/演示风险。
4. **AC6 audit_event 行数不变未能精确测量**：`/api/audit?limit=200` 已到上限，无法用它证明表行数不变；已用“三张业务表不变 + 代码只读审查 + 既有 drain 语义”替代，如实标注。
5. **AC2 guard +1 为 JVM 证据，非 live**：demo 确定性 LLM 不产生“没调工具却声称已退款”，故 live `guardBlocks.today` 恒为 0；+1 由 `PlanExecutionTest` / `SupervisorCardTest` 断言。
6. **环境事实**：biz-mock 未起 postgres profile，实际跑 `jdbc:h2:mem:shoppilot`（不是 docker 的 15432）。本轮 live 结论不依赖持久库；但这也解释了审计历史与业务库不一致。

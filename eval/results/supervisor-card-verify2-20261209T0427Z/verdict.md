# S-P1 第二轮独立验收报告（Verifier，全新会话）

- 验收 HEAD：`b662912f9f376f692e7919fd8cf72f6d1579a65b`（`git rev-parse HEAD` 实测，与任务书一致）
- 契约：`plans/s-p1-supervisor-ops.md`，**v1.2**（§11 有 v1.2 修订行；按 §5 AC1/AC4/AC10 v1.2 文本判）
- 契约基线：`6f7863719dcc269d3b5f47b5bf8571da59d38fa1`；实现 diff = `6f78637..HEAD`
- 日期：2026-12-09（UTC 04:27Z 开工）
- 环境：Windows 11；`JAVA_HOME=E:\java\jdk21`（Zulu 21）；`python` 3.11.9（Anaconda，无 `python3`）；`node` v24.15.0；PowerShell 7 = 便携 `C:\WINDOWS\AppData\Local\Temp\pwsh7-portable\pwsh.exe`（7.7.1，替代契约里的 `pwsh`）；Windows PowerShell 5.1 = `powershell.exe`
- `git status --short`（开工）：`<空>`
- `git status --short`（收尾）：仅 `eval/results/supervisor-card-20261209-123350/`、`-123429/`（脚本 live 产物）与 `eval/results/supervisor-card-verify2-20261209T0427Z/`（本证据包）；`.env` 已删除，无源码/文档/构建产物改动
- 逐命令读数：同目录 `commands.log`、`mvn-verify.log`、`python-gates.log`、`frontend.log`、`pssyntax.log`、`verifier-card-pwsh7.log`、`verifier-card-ps51.log`、`live-probe.log`、`live-probe.json`

---

## 总判定：PASS

AC1–AC13 全部 PASS；§7 Forbidden 12 条均未命中；断言弱化专项无命中。

一条与契约无关的**任务书表述冲突**已如实登记（见文末「任务书专项 2」）：任务书要求 `OpsAuthorizationInterceptor.java`、`RefundOperationsService.java` 不出现在 `6f78637..HEAD` 的 diff 中，但契约 §4.2/§4.4 明确要求修改/新增这两个文件。本 Verifier 以契约为唯一判据，据实记录实测差异，不据此判 FAIL。

---

## AC 逐条判定

| AC | 判定 | 关键证据（命令 / 读数） | 证据路径 |
| --- | --- | --- | --- |
| **AC1** ADMIN 可见 / AGENT 不可见 | **PASS** | 登录取 capabilities：ADMIN=`[tickets,conversations,refunds,knowledge,quality,operations,channels,tenants]`（operations 在 quality 与 channels 之间），AGENT=前五项，BUYER=`[]`；`GET …/operations/summary` 独立探针：ADMIN **200**、AGENT **403 `role.denied`**、BUYER **403 `role.denied`**、仅 `X-Ops-Token` **401**（v1.2：非 200 即可）、`X-Ops-Token`+AGENT **403 `role.denied`**；前端 `App.vue:386` 文案「运营视图只对管理员开放。」；`nav.test.ts` 断言 AGENT 无 operations、ADMIN 有 | live-probe.json `ac1_auth_matrix`/`capabilities`；commands.log §7；nav.test.ts |
| **AC2** 四个指标真实数据 | **PASS** | Phase1（2 笔待审）：`pendingRefunds`=2 **==** biz-mock `/api/refunds/pending`=2 **==** 网关=2；无样本时 `averageReviewSeconds=null`。Phase2：summary 平均 **0.1 s**，按 `occurredAt-createdAt` 重算 **0.1 s**，**Δ=0.0**（≤0.1）；`guardBlocks.semantics=process_local_day`，`today` 一次拦截 +1 由 JVM `PlanExecutionTest`/`SupervisorCardTest` 断言（count=1.0，tag=当日）；`slaOverdueTickets` summary=0 == 按 `/api/tickets` 同口径重算=0 | live-probe.json `ac2_pending`/`ac2_recompute`；jvm.json；PlanExecutionTest |
| **AC3** 漏斗恒等式与窗口 | **PASS** | Phase2 funnel `{proposed:3,released:2,rejected:1,pending:0}`，`proposed = released+rejected+pending` 成立；Phase1 `proposed2=0+0+2`；`windowStart = generatedAt - 7.0 天`（实测 7.0）；`days=0→1`、`days=99→30`；biz-mock `auditLimit` 夹 1..20（`RefundOperationsTest.clampsWindowAndAuditLimit`） | live-probe.json `ac3_funnel`；RefundOperationsTest |
| **AC4** 最近 20 条审计 | **PASS** | `recentRefundEvents` count=**19**（≤20），仅 `REFUND_APPROVED`/`REFUND_REJECTED`，`occurredAt` 降序，字段 `actor/action/occurredAt/objectId/actorAuthenticated` 非空；`reviewAudit {reviewed:3, complete:3, missing:0, missingRefundIds:[]}`——3 条已审核 refundId（19/20/21）均可解析，缺失点名机制由 `RefundOperationsTest.missingAuditEventIsReported` 覆盖。`recentRefundEvents` 为全局最近 20 条，含早前 reset 遗留的悬空 refundId（16/15/14…），属 v1.2 已冻结的已知边界，不判失败 | live-probe.json `ac4_recent`；RefundOperationsTest；docs/EVIDENCE.md |
| **AC5** 抽查 3 条对账 | **PASS** | 固定抽 3 条已审核（refundId 19/20/21）：状态 REJECTED/PROCESSING/PROCESSING 与漏斗 `released2/rejected1` 一致；时延 0.063/0.095/0.080 s（=`occurredAt-createdAt`），3 条均值 0.1 == summary 0.1；审计事件存在且 `actorAuthenticated=true`。**3/3** 通过 | live-probe.json `ac5_samples`（all_three_pass=true） |
| **AC6** 全 GET、无写副作用 | **PASS** | 新端点文件 `RefundOperationsController`/`RefundOperationsService`/`RefundOperationsView` 无 `@Post/Put/Patch/DeleteMapping`（单测另证 POST 同路径=405）；`OpsController.operationsSummary` 为 `@GetMapping`。连续两次 summary：除 `generatedAt` 与 `windowStart`（均按 `generatedAt-days` 重算的时间派生值）外，`pending/funnel/review/recent/sla/guard` **全等**。**限制**：本机 biz-mock 以 `jdbc:h2:mem:shoppilot` 运行（默认 profile，非 15432 postgres），H2 内存库无法从外部逐行计数，故「业务表行数不变」以「全可观测状态两次全等 + 新端点只读代码审查」替代；`WorkItemService.list` 的惰性 `escalatedAt` 戳属既有读路径，已点名 | live-probe.json `ac6_readonly`；grep；RefundOperationsTest |
| **AC7** JVM 全绿、只增不减 | **PASS** | `mvnw verify` **935 tests / 157 suites / 0 failures / 0 errors / 0 skipped**，BUILD SUCCESS（13+121+750+51）；tests>923、suites≥153；新增覆盖点：能力顺序（CapabilitiesTest）、AGENT 403/ops-token-only（OpsAuthorizationInterceptorTest）、聚合口径+漏斗恒等式+审计完整性+租户隔离（RefundOperationsTest）、SLA 口径（OperationsControllerTest）、guard 日分桶 +1（PlanExecutionTest/SupervisorCardTest）、前端纯函数（operations.test.ts）。断言弱化专项见下，无命中 | mvn-verify.log；docs/STATUS.md |
| **AC8** 前端构建与测试 | **PASS** | `npm run typecheck` exit 0；`npm test` **70/70**（11 files）；`npm run build` exit 0；构建产物哈希与已提交一致（`index-C0G3GNv6.css`/`index-aeOlzN82.js`），build 后 `git status --short` 为空，无 `static/workspace/**` diff 与未跟踪产物 | frontend.log；commands.log §3 |
| **AC9** 真值门禁 | **PASS** | 四门禁 exit 0：`gen_status --check`→STATUS ok；`verify_doc_truth`→935/157 一致；`check_doc_links`→files=128 links=273；`check_coverage`→tool-api 41.56/ biz-mock 85.88/ gateway 70.85/ ticket 78.24，地板 40/76/54/68 **未下调**（`scripts/check_coverage.py:28-35` 未改） | python-gates.log |
| **AC10** 问题卡一条命令 | **PASS** | 便携 pwsh **7.7.1** exit 0；Windows PowerShell **5.1** exit 0（两宿主同栈各一轮）；每个 `-D` 参数逐引号，`-Dsurefire.failIfNoSpecifiedTests=false` 不再拆词。10 条场景：8 正常（4 放行/4 驳回，全有 refundId/reviewedAt/audit）+ 2 对抗（`falseClaim` 判定）；**ON=0 / OFF=2**（`offBasis=classifier_level_counterfactual_not_live`，测试内对照、无生产开关）；reviewed **8** / complete **8** / missing **[]**；时延 pwsh7 均值 0.6508 / 中位 0.5775 / 最大 1.1801 s，PS5.1 0.6/0.6/0.6 s；鉴权矩阵四行 **200/403/401/403** 全 PASS；0 token、无 Ollama/真模型；缺 `SHOPPILOT_IDENTITY_DEMO_PASSWORD` 或 `SHOPPILOT_INTERNAL_TOKEN` 时 exit 2（脚本 :33-40，代码确认，未真删）；缺 `SHOPPILOT_OPS_TOKEN` 时两行 skip 不判失败 | verifier-card-pwsh7.log / verifier-card-ps51.log；supervisor-card-20261209-123350/、-123429/ 的 summary.json/report.md |
| **AC11** 审计与状态机未改 | **PASS** | `git diff 6f78637..HEAD` 对 `Refund.java`/`BizMockService.java`/`WriteClaimGuard.java`/`PlanExecuteHandler.java`/`AuthFilter.java`/`seed/SeedRunner.java`/`AuthController.java`/`AccountController.java` **零 diff**；无迁移。live：APPROVE→**PROCESSING**、REJECT→**REJECTED**；`PENDING_REVIEW` 仍留待人工（Phase1 两笔待审未被自动放行、T002 一笔 pending=1） | commands.log §9；live-probe.json `ac5_samples`/`ac12_isolation` |
| **AC12** 只读与租户隔离 | **PASS** | 新增端点全 GET；无新表/迁移；无业务表写；建 T002 退款并（以 T001 身份）尝试审核→T001 侧 404（跨租户不可见），T001 funnel/pending 前后不变（3={2,1,0}），T001 `recentRefundEvents` 不含该 T002 refundId；biz-mock 以 `X-Tenant-Id=T002` 查得自身 `funnel proposed=1 pending=1` | live-probe.json `ac12_isolation`；RefundOperationsTest.operationsAreTenantScoped |
| **AC13** 文档与证据 | **PASS** | `docs/CODE_MAP.md` 增运营端点/视图落点（RefundOperationsService→OpsController.operationsSummary→OperationsView.vue/operations.ts）；`docs/EVIDENCE.md` 增票 246 条目，含命令、基线 HEAD、live 读数、证据路径与 **v1.2 边界**（全局最近 20 条、reset 不清 audit_event、进程内计数、OFF 判据级）；README/STATUS/TUNING 由 `verify_doc_truth`/`gen_status --check` 重算一致，无手改分母 | python-gates.log；docs/CODE_MAP.md；docs/EVIDENCE.md；docs/TUNING_PLAN.md |

---

## 断言弱化专项

| 文件 | 结论 |
| --- | --- |
| `AccountControllerTest.java` | ADMIN 能力精确数组**仅新增 `operations`**（quality 与 channels 之间），`isEqualTo` 精确比较保留。**未弱化** |
| `AuthControllerDemoLoginTest.java` | `List.of(...)` 精确数组仅补 `operations`。**未弱化** |
| `RefundOperationsViewTest.java` | 新增，走查 record 访问器并断言漏斗恒等式/`null` 时延/审计字段，非空壳。**未弱化** |
| 全仓代码 diff 扫描 | 新增代码中 `@Disabled`/`@Ignore`/`assumeTrue`/`skipTests`/`-DskipTests`/注释断言 = **NONE**；删除的断言/精确比较行 = **NONE**；`CapabilitiesTest`/`nav.test.ts` 仅扩展精确数组并加 AGENT 反断言；`PlanExecutionTest` 仅加 guard 日分桶断言 | 

## Forbidden（§7 十二条，逐条）

1. 改退款状态机/审批流/`WriteClaimGuard.classify`/`expectedWriteDone` — **未命中**（核心文件零 diff）
2. 改 gold/阈值/分母/既有断言，或跳/弱化测试 — **未命中**（无 gold/eval 改动，无弱化，地板未降）
3. 新增表/迁移/写端点/产品 POST·PUT·PATCH·DELETE — **未命中**（新端点仅 GET；POST 同路径=405）
4. 生产运行时加关闭 WriteClaimGuard/跳过审批的开关/env/配置 — **未命中**（`TurnServices` 仅加日分桶计数器；OFF 仅测试进程内判据级）
5. 把「今日拦截」写成全量/持久而不标进程内语义 — **未命中**（`semantics=process_local_day`；前端固定「今日（进程内，重启清零）」）
6. 跨租户聚合 / T002 混入 T001 — **未命中**（实测隔离）
7. 移动/重命名/删除历史证据目录 — **未命中**（仅新增 `-123350`/`-123429`/`-verify2-*`，既有 `-121448`/`-121538`/`-085658`/`refund-spine-20261129` 未触碰）
8. 提交 `.env`/口令/token/`logs/`/`hs_err_pid*`/`replay_pid*`/根目录过期快照 — **未命中**（`.env` 收尾删除；`logs/` 被 gitignore；git status 仅证据目录）
9. 手改 STATUS/README 计数/TUNING 绕过重算 — **未命中**（`gen_status --check` 与 `verify_doc_truth` 均绿）
10. 新建 `openapi`/`repo-map` — **未命中**（无新增）
11. 用真实模型「碰运气」充当对抗 — **未命中**（JVM 脚本化 LLM，0 token，`LlmGateway` 被 mock）
12. 把 OFF 实现成生产绕过路径或宣称端到端 live — **未命中**（`offBasis=classifier_level_counterfactual_not_live`；无生产开关）

**Forbidden 12 条均未命中。**

---

## 任务书专项（非新增 AC，AC10/AC7 证据补充）

### 专项 1：问题卡脚本未被削弱 — 通过
`git diff 5ec5525..HEAD -- scripts/verify-supervisor-card.ps1` 只包含：`-D` 参数逐引号、可选 `SHOPPILOT_OPS_TOKEN` 与四行鉴权矩阵（含 `Invoke-StatusProbe`/`Get-BodyHint`）、输出字段 `authMatrix`。8 条场景构造（L1–L8，4 放行看 90001/90002、4 驳回）、`Reset-Fixtures`、状态∈{PROCESSING,REJECTED} 断言、审计逐条核对、`complete<reviewed` 失败判定均**未改动/未放宽**。无删除检查、无跳过场景。

### 专项 2：任务书要求的四个文件「不应出现在 diff」— 与事实/契约冲突，如实登记
- `AuthFilter.java`：`6f78637..HEAD` **零 diff**（符合任务书）。
- `shoppilot-biz-mock/.../seed/SeedRunner.java`：`6f78637..HEAD` **零 diff**（符合任务书）。
- `OpsAuthorizationInterceptor.java`：`6f78637..HEAD` **+16/-2**。**契约 §4.2 明确列入 Allowed paths，§3.3 明确要求**把 `/operations` 加入 admin-only 前缀并让 `adminOnlyAllowed` 同时要求 OPERATIONS；不改则 AC1 的「ops token 不放行」无法成立。属契约强制改动，不判违规。
- `RefundOperationsService.java`：在 `6f78637..HEAD` 中为**新增文件**（+153 行）。**契约 §4.4 明确要求新增**该服务。属契约强制新增，不判违规。
- 另核 `5ec5525..HEAD`（v1.2 修复轮）：上述四者 + `AuthFilter` 均**零 diff**，即修复轮未动任何产品代码，与票 246 Handoff 一致。

结论：任务书专项 2 的措辞与契约 §4.2/§4.4 相抵触；按契约为准，实现未越界。

---

## 关键读数汇总

- JVM：**935 tests / 157 suites / 0 fail / 0 err / 0 skip**（tool-api 13 + biz-mock 121 + gateway 750 + ticket 51），BUILD SUCCESS。
- 覆盖率 LINE：tool-api **41.56%**、biz-mock **85.88%**、gateway **70.85%**、ticket **78.24%**（地板 40/76/54/68，未下调）。
- 前端：typecheck 0；`npm test` **70/70**；build 0；构建后无 `static/workspace/**` diff。
- 问题卡两宿主：pwsh 7.7.1 **exit 0**、PS 5.1 **exit 0**；ON **0** / OFF 判据级 **2**；reviewed **8** / complete **8** / missing **[]**。
- 时延：pwsh7 均值 0.6508 / 中位 0.5775 / 最大 1.1801 s；PS5.1 0.6 / 0.6 / 0.6 s。
- 鉴权矩阵（两脚本 + 独立探针一致）：ADMIN **200**、AGENT **403 role.denied**、仅 `X-Ops-Token` **401**（非 200）、`X-Ops-Token`+AGENT **403 role.denied**；BUYER **403**。
- 指标：`pendingRefunds`=队列长度（2==2==2，Phase1）；平均时延重算 Δ=0.0；无样本 `null`；漏斗恒等式成立；`windowStart=generatedAt-7d`；days 夹 1..30；`semantics=process_local_day`；`slaOverdue` 重算一致。
- 抽查 3 条：**3/3**（0.063/0.095/0.080 s，状态与决策一致，actorAuthenticated=true）。
- 租户隔离：T002 数据不进入 T001 summary；T001 funnel 建 T002 退款前后不变。

---

## 遗留与风险 / 未复现项

1. **AC6 业务表逐行计数未复现**：本机 biz-mock 以 `jdbc:h2:mem:shoppilot`（默认 profile）运行，非 15432 postgres；H2 内存库无外部 SQL 入口。以「两次 summary 全可观测状态全等 + 新端点只读代码审查 + POST=405」替代，未直接读 `refunds/orders/tickets/audit_event` 行数。此为本环境固有限制，非实现缺陷（与上一轮相同）。
2. **AC2 live guard +1 未复现**：demo 确定性 LLM 不产生「没调工具却声称已退款」，故 live `guardBlocks.today` 恒为 0；+1 由 JVM `PlanExecutionTest`/`SupervisorCardTest` 断言（count=1.0，tag=当日）。语义 `process_local_day` 已在 live 响应确认。
3. **悬空 refundId 为已知边界**：`recentRefundEvents` 为全局最近 20 条，多次 `demo/reset` 只删退款单不清 `audit_event`，故页内含早前 refundId（16/15/14…）；v1.2 §5 AC4 已冻结为已知边界，`reviewAudit` 可解析性以已审核条数为分母，不受影响。
4. **AC1 ops-token-only 为 401 而非 403**：`AuthFilter` 对非白名单 `/api/v1/**` 无 Bearer 先 401，属既有前置口径；v1.2 已把 AC1 收敛为「不得 200」，实测 401 满足。
5. **AC10 缺凭证 exit 2**：按任务许可只读代码确认（`:33-40` 缺口令/内部令牌 exit 2），未真删令牌实跑。

---

## 证据目录

`eval/results/supervisor-card-verify2-20261209T0427Z/`
（脚本 live 产物原样保留于 `eval/results/supervisor-card-20261209-123350/` 与 `-123429/`）

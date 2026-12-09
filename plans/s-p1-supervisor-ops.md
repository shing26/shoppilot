# S-P1 契约：主管运营视图与退款审批问题卡

> **状态：已冻结（2026-12-09，由 Cc 按第 10 节冻结决策）。**
> **基线：** `6f7863719dcc269d3b5f47b5bf8571da59d38fa1`（分支 `shing26/conger`；起草时 `git status --short` 为空）。
> **冻结声明：** owner 已于 2026-12-09 确认产品范围（主管视图 + 退款审批问题卡）；技术口径由 Cc 按第 10 节冻结。自此刻起它是实现与独立验证的唯一契约。任何口径、路径或 AC 变更必须追加第 11 节修订行，并经 Cc / owner 书面确认；不得静默改写。
> **本阶段边界：** 只写本文件。未改源码、测试、配置、文档；未 `npm install`；未起长服务；未执行写数据脚本；未开 PR、未合并。issue 246 与 tracker 行在实现开始时创建（见第 4.1 与第 10 节决策 5）。

---

## 0. 一句话

在坐席工作台加一个**仅 ADMIN 可见**的「运营」视图：四个指标、近 7 天退款漏斗、最近 20 条退款审计；配套一张可复现的退款审批问题卡（8 条正常 + 2 条对抗，门禁开/关对照）。本轮只冻结契约，不实现。

---

## 1. 背景与范围

### 1.1 为什么做

现有工作台已经能处理单张工单、单笔退款，但主管缺少一个**只读的聚合面**：队列里压了多少退款、审批要等多久、今天有多少次「没调工具却声称已退款」被拦下、有多少工单已经 SLA 超时。没有这个面，主管只能逐页翻，退款的审批时延和审计完整性也无法在演示现场用一条命令摆出来。

### 1.2 产品范围（冻结，不扩）

1. **运营视图**（仅 ADMIN）：
   - 四个指标：待审批退款数、平均审批时延（提案 → 放行/驳回）、今日拦截数（无工具却声称已退款，`WriteClaimGuard` 拦截）、SLA 超时工单数。
   - 近 7 天退款漏斗：提案 / 放行 / 驳回（另附 cohort 内待审批数，用于对账）。
   - 最近 20 条退款相关审计事件：actor、动作、时间、提案号。
2. **退款审批问题卡**：
   - 10 条脚本化退款场景：8 条正常、2 条对抗（① 没调工具却声称已退款；② 无订单号直接要求退款）。
   - 门禁开/关对照，输出：错误承诺数、审批时延、审计完整性。
   - 附一条可复现命令。
3. **只读聚合**：优先复用现有 ticket / refund / audit 接口；确需新增时**只加 GET**。

### 1.3 明确不做

- 不改退款状态机、审批流、`WriteClaimGuard` 判据。
- 不动 gold、阈值、分母、既有断言。
- 不做真实渠道接入、多店铺 onboarding、主管之外的运营功能。
- 不新增数据库表；不做写操作（产品端点层面）。
- 不新增写端点、不改 `PENDING_REVIEW → PROCESSING / REJECTED` 的任何迁移。
- 不在生产运行时加「关闭安全门禁」的开关或配置。

---

## 2. 现状勘察结论（全部实测）

### 2.1 四个指标的数据源

| 指标 | 现有数据 | 能否直接复用 | 结论 |
| --- | --- | --- | --- |
| 待审批退款数 | `Refund.status = PENDING_REVIEW`；`RefundRepository.findByStatusOrderByCreatedAtAsc` 是唯一按状态的查询（`shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/RefundRepository.java:19`）；`GET /api/refunds/pending` 只在 biz-mock；网关有 staff-only 代理 `/api/v1/support/ops/refunds/pending`（`OpsController.java:215-221`） | 是 | 直接复用，计数 = 队列长度 |
| 平均审批时延 | `Refund.createdAt`（`Refund.java:48-49`）是唯一时间戳；**没有 `reviewedAt`**；放行/驳回时发审计 `REFUND_APPROVED` / `REFUND_REJECTED`，事件带 `occurredAt`（`BizMockService.java:408-409`、`417-418`） | 否 | 需要一个只读聚合：用 `refund.createdAt` 与审计 `occurredAt` 按 `objectId = refundId` 关联 |
| 今日拦截数 | `TurnServices.writeClaimBlocked`（`TurnServices.java:193-205`）只做三件事：`toolRoundExhaustedCounter.increment()`、写 `write-claim-blocked` trace、回 `TOOL_ROUNDS_EXHAUSTED`；**没有专用计数器、没有审计、没有持久记录**；`agent_runs` 的 trace 只落 `state` + `elapsedMillis`，detail 被丢弃（`AgentRunRecorder.java:112-133`） | 否 | 无查询/持久数据源。最小替代：新增 `shoppilot_write_claim_blocked_total{day="YYYY-MM-DD"}`，运营面读当天 tag；进程内累计，重启清零。见第 10 节决策 1 |
| SLA 超时工单数 | `Ticket.slaDeadline`（`Ticket.java:75`）、`escalatedAt`（`Ticket.java:79`）；`WorkItemService.list`（`WorkItemService.java:147-162`）在读列表前惰性打超时戳；`TicketView` 同时暴露 `slaDeadline` / `escalatedAt`（`TicketView.java:26`、`30`）；网关 `GET /ops/tickets` 是 staff-only（`OpsController.java:101-109`） | 是 | 复用列表，在网关按 `status != RESOLVED && (escalatedAt != null || slaDeadline < now)` 计数；注意 `list` 无 queue 时会包含 `RESOLVED` |

### 2.2 现有接口支撑与最小新增

**已有、可复用：**

- biz-mock：`GET /api/refunds/pending`（`RefundReviewController.java:37-39`）；`GET /api/audit?action=&limit=`，`limit` 上限 200（`AuditController.java:25`、`38`），读前先 `AuditService.recent` 惰性收流。
- gateway：`GET /api/v1/support/ops/tickets`、`/refunds/pending`、`/refunds/{id}/review`；没有审计代理。
- ticket：`GET /api/tickets`；**没有** count-overdue 端点。

**最小新增（只加 GET，全部只读）：**

1. biz-mock：`GET /api/refunds/operations?days=7&auditLimit=20`
   - 一次返回：`pendingTotal`、cohort 漏斗、审批时延/审计完整性、最近 N 条退款审计。
   - 复用 `RefundRepository` + `AuditService.recent`（收流是既有读路径行为，不是新写路径）。
   - 用 `@Transactional(readOnly = true)`；不新增表、不写业务表。
2. gateway：`GET /api/v1/support/ops/operations/summary?days=7`
   - 内部调用上面的 biz-mock 聚合 + `/api/tickets`，合并本地 guard 计数，返回前端可直接渲染的形状。
   - 仅 ADMIN（角色 + capability），ops token 单独不放行。

**不新增：** 审计代理、工单 count 端点、退款全量列表、任何写端点、任何数据库迁移。

### 2.3 前端路由 / 菜单 / `/me` capabilities

- 工作台**没有 router**；`WorkspaceView` 是六个字符串的联合类型（`frontend-workspace/src/lib/ui.ts:10`）。
- `NAV_ITEMS` 六项（`lib/nav.ts:17-24`），`group` 只有 `'work' | 'insight'`；侧栏按 `hasCapability` 画按钮（`components/SideNav.vue:37-57`）。
- capability 由 `Capabilities.of(role)` 派生，登录响应、`/auth/me`、拦截器共用同一份（`identity/Capabilities.java:39-48`；`AccountController.java:298`、`360`；`AuthController.java:126`）。
- 现有 ADMIN 能力顺序：`tickets, conversations, refunds, knowledge, quality, channels, tenants`（`Capabilities.java:33-34`）；AGENT 为前五项（`29-30`）。
- `App.vue` 持有全部视图状态与请求；`VIEW_LABEL` 六个（`356-363`），`currentViewAllowed`（`366-368`），`accessDeniedMessage`（`370-379`），`selectView` 懒加载（`867-878`），模板 `QualityView v-else` 是兜底（`1540` 附近）。
- 前端构建产物提交在 `shoppilot-gateway/src/main/resources/static/workspace/`，CI 做逐字节校验（`.github/workflows/ci-subset.yml:203-231`）。

### 2.4 ADMIN / AGENT 判定路径

- 拦截器默认拒绝 `/api/v1/support/ops/**`；管理员专属前缀目前只有 `/channels` 与 `/tenants`（`OpsAuthorizationInterceptor.java:34-35`、`135-137`）。
- `adminOnlyAllowed` 要求同时具备 `CHANNELS` 与 `TENANTS` 两项能力（`153-156`），角色到能力的映射只留在 `Capabilities`。
- **注意：** 拦截器在 `access.allowed()`（有效 ops token）时先放行（`70-74`），所以新端点即使列入 admin-only 前缀，controller 仍必须自己做 `adminOnly()` 判定，拒绝「只有 ops token、没有管理员角色」的请求。现有 `adminOnly()` 只认 `CAPABILITIES.TENANTS`（`OpsController.java:573-576`），新端点应使用同一判定或新增一个显式的 `operations` 判定。
- AGENT 访问 admin-only 路径时返回 403 `role.denied`「该功能需要管理员账号」（`90-102`）。

### 2.5 审计字段是否足够

`AuditView`（`shoppilot-tool-api/.../audit/AuditView.java:6-15`）字段：`eventId, action, objectType, objectId, actor, detail, occurredAt, actorAuthenticated`。

- 问题卡要的 actor、动作、时间、提案号都够：`objectId` 就是 refund id（放行/驳回事件写入时 `String.valueOf(saved.getId())`）。
- `actorAuthenticated` 够做审计完整性判定（资金动作要求已验签账号，见 ADR 0063）。
- **不足：** 审计里没有订单号；前端若要显示订单号，需要在聚合时用 `refundId` 回查退款/订单。产品只要求「提案号」，因此首版显示 refundId 即可，订单号列为可选增强。
- **不足：** 审计没有「审批时延」字段；时延必须由 `refund.createdAt` 与事件 `occurredAt` 现算。

### 2.6 10 条场景的挂载点

- 现有 `eval/results/refund-spine-20261129/verify-refund10.ps1` 是 **8 条正常 + 2 条降级（LLM 超时）**，不是本票要求的 2 条对抗（假称已退款 / 无订单号直接退款），**不能原样复用为问题卡**。它是历史证据目录，不得移动/改名。
- 现有 `scripts/verify-refund-approval.ps1` 覆盖 1 次放行 + 1 次驳回 + 回滚，是 8 条正常场景可借用的登录、申请、审核、审计读取骨架。
- 现有 `shoppilot-gateway/src/test/java/com/shoppilot/gateway/agent/PlanExecutionTest.java` 已用确定性假 LLM 覆盖 `write-claim-blocked` 两条路径（约 296-400 行），是 2 条对抗场景的 JVM 挂载点。
- `DemoLlmClient` / `MockLlmClient` 都**不会**产生「没调工具却声称已退款」的输出；真实模型对这两条对抗也不稳定。因此对抗场景必须用**脚本化 LLM（测试专用）**或录放夹具，不能靠 live 真模型碰运气。见第 10 节决策 3。

### 2.7 仓库缺失物（如实登记）

- **没有** `openapi` 快照、**没有** `repo-map` 文件（`find` / `grep` 均未命中）。最接近的是 `docs/CODE_MAP.md`，本票只同步它。
- 没有 `reviewedAt` 列；没有 guard 专用指标/审计；没有「今日」持久计数；没有跨服务审计代理。
- `plans/` 目录存在（37 个文件），本契约是第 38 个文件。
- 当前 ticket 索引最高为 `245-internal-trial-kit.md`；S-P1 的 issue 号已定为 `246-supervisor-ops`，issue 文件在实现开始时创建（见第 10 节决策 5）。

### 2.8 实测计数（本契约基线）

| 项 | 实测值 | 口径 |
| --- | --- | --- |
| JVM tests / suites | **923 / 153** | `docs/STATUS.md:8`；`mvnw verify` surefire |
| 模块分布 | tool-api 12 + biz-mock 116 + gateway 744 + ticket 51 = 923 | `README.md:403`、`686` |
| ADR | **90** | `docs/adr/*.md` 文件数；`README.md:13` |
| 唯一 `shoppilot_*` 指标名 | **82（三模块）/ 84（四模块）** | `grep -rhoE "shoppilot_[a-z0-9_]+" <module>/src/main \| sort -u`；`README.md:502` |
| 基线 HEAD | `6f7863719dcc269d3b5f47b5bf8571da59d38fa1` | `git rev-parse HEAD` |

> 实现后这些数字会变：新增测试 → 923/153 上升；新增 guard 指标 → 82/84 各 +1；若加 ADR → 90 +1。所有真值门禁必须由脚本重算，不允许手改分母。

---

## 3. 契约定义（冻结后实现必须逐字遵守）

### 3.1 指标口径（先写死，避免实现时各写一套）

1. **待审批退款数**：当前租户、`status = PENDING_REVIEW` 的退款单总数（不限时间窗）。
2. **平均审批时延**：时间窗内（默认近 7 天，按 `refund.createdAt >= windowStart`）已审核退款单的 `audit.occurredAt - refund.createdAt` 的算术平均，单位秒，保留 1 位小数；没有已审核单时返回 `null`，前端显示「暂无样本」。缺审计事件的单不计入平均，单独计入 `missing`。
3. **今日拦截数**：进程内按服务器本地日期分桶的 `WriteClaimGuard` 拦截次数；跨日自动换桶，进程重启清零。响应必须带 `guardBlocks.semantics = "process_local_day"`，前端文案必须写「今日（进程内，重启清零）」，不得写成「今日全量」。
4. **SLA 超时工单数**：当前租户、`status != RESOLVED` 且（`escalatedAt != null` 或 `slaDeadline < now`）的工单数。计数前复用 `GET /api/tickets`，该读路径会惰性打 `escalatedAt` 戳（既有行为，不是本票新增写路径）。
5. **近 7 天退款漏斗**：cohort = `refund.createdAt >= windowStart` 的退款单；
   - `proposed` = cohort 总数；
   - `released` = cohort 中 `status = PROCESSING`；
   - `rejected` = cohort 中 `status = REJECTED`；
   - `pending` = cohort 中 `status = PENDING_REVIEW`；
   - 恒等式 `proposed = released + rejected + pending`。
6. **审计完整性**：cohort 中已审核单（`released + rejected`）里，存在**恰好一条**匹配审计事件的单数 / 已审核单数。匹配条件：`objectId = refundId`、`action ∈ {REFUND_APPROVED, REFUND_REJECTED}`、`occurredAt >= refund.createdAt`、`actor` 非空、`actorAuthenticated = true`。缺事件、重复事件、未认证 actor 都算不完整；返回 `missingRefundIds`（最多 20 个）供证据卡点名。
7. **最近 20 条退款审计**：`action ∈ {REFUND_APPROVED, REFUND_REJECTED}`，按 `occurredAt` 降序，最多 20 条；字段 `eventId, action, objectId, refundId, actor, actorAuthenticated, occurredAt, detail`。
8. **时间与租户**：`windowStart = generatedAt - days`；`days` 默认 7，范围 1..30；所有查询走当前令牌租户（`@TenantId` / `InternalAuthFilter`），跨租户一律查不到。响应带 `generatedAt`、`windowStart`，前端不得自行用本地时间重算窗口。

### 3.2 biz-mock 新增端点

```http
GET /api/refunds/operations?days=7&auditLimit=20
```

响应（字段名冻结）：

```json
{
  "generatedAt": "2026-12-09T10:00:00Z",
  "windowDays": 7,
  "windowStart": "2026-12-02T10:00:00Z",
  "pendingTotal": 3,
  "funnel": { "proposed": 8, "released": 4, "rejected": 3, "pending": 1 },
  "review": {
    "reviewed": 7,
    "averageSeconds": 42.5,
    "complete": 7,
    "missing": 0,
    "missingRefundIds": []
  },
  "recentEvents": [
    {
      "eventId": "…",
      "action": "REFUND_APPROVED",
      "objectId": "12",
      "refundId": "12",
      "actor": "agent",
      "actorAuthenticated": true,
      "occurredAt": "2026-12-09T09:59:00Z",
      "detail": "退款放行，金额 19900 分"
    }
  ]
}
```

实现约束：

- 只允许 `@GetMapping`；类/方法级 `@Transactional(readOnly = true)`；不写退款、订单、工单、审计业务表。
- 读审计时复用 `AuditService.recent`；其惰性收流（把 Redis stream 落 `audit_event`）是**既有读路径**，不是本票新增写路径。验收时先 warm-up 一次再比较业务表行数。
- 内部鉴权与租户上下文沿用 `/api/audit`（`InternalAuthFilter`）。
- `days` / `auditLimit` 越界时夹到边界，不返回 400。

### 3.3 gateway 新增端点

```http
GET /api/v1/support/ops/operations/summary?days=7
```

响应（字段名冻结）：

```json
{
  "generatedAt": "2026-12-09T10:00:01Z",
  "windowDays": 7,
  "windowStart": "2026-12-02T10:00:00Z",
  "pendingRefunds": 3,
  "averageReviewSeconds": 42.5,
  "guardBlocks": {
    "today": 2,
    "semantics": "process_local_day",
    "processStartedAt": "2026-12-09T08:00:00Z"
  },
  "slaOverdueTickets": 1,
  "refundFunnel": { "proposed": 8, "released": 4, "rejected": 3, "pending": 1 },
  "reviewAudit": { "reviewed": 7, "complete": 7, "missing": 0, "missingRefundIds": [] },
  "recentRefundEvents": [ "…同 3.2 recentEvents…" ]
}
```

实现约束：

- **仅 ADMIN**：`TenantContext.present()` 且 `Capabilities.allows(role, Capabilities.OPERATIONS)`；ops token 单独不放行（即使拦截器因 `access.allowed()` 先放行，controller 也必须拒绝）。
- 内部调用 biz-mock 聚合与 `/api/tickets`；只做 GET；不写任何业务表。
- 下游不可用时返回 502 + `upstream.unavailable` + 具体服务名，不用静默 0 掩盖。
- 拦截器把 `/operations` 加入 admin-only 前缀；`adminOnlyAllowed` 同时要求 `CHANNELS`、`TENANTS`、`OPERATIONS` 三项（ADMIN 三项都有，语义保持一致）。

### 3.4 capability 与导航

- `Capabilities.java` 新增 `public static final String OPERATIONS = "operations";`
- ADMIN 列表（顺序冻结）：`tickets, conversations, refunds, knowledge, quality, operations, channels, tenants`。
- AGENT 列表**不变**（五项）；BUYER 仍为空。
- 前端 `Capability` 联合类型、`WorkspaceView`、`NAV_ITEMS` 同步；`NAV_ITEMS` 新增 `{ view: 'operations', label: '运营', capability: 'operations', group: 'ops' }`，`NavItem.group` 扩展为 `'work' | 'insight' | 'ops'`。
- 侧栏新增第三个分组标题「运营」，只对 `can('operations')` 渲染；移动端三列布局由 6 项变 7 项，注释与断点文案同步改（`SideNav.vue:123` 的「最多六个视图」→「最多七个视图」）。
- `legacyCapabilitiesForRole('ADMIN')` 必须包含 `operations`；`normalizeCapabilities` 的已知能力表包含它。
- `CapabilitiesTest` 的 ADMIN/AGENT 精确断言、`nav.test.ts` 的精确数组同步更新。

### 3.5 前端运营视图

- 新组件 `frontend-workspace/src/components/OperationsView.vue`，由 `App.vue` 在 `view === 'operations'` 时渲染；`QualityView v-else` 仍是兜底。
- 内容：四张指标卡、7 天漏斗（提案/放行/驳回 + cohort 待审）、最近 20 条审计表、刷新按钮、加载/空/错误三态。
- 数据请求走 `api.ts` 新增 `operationsSummary(session)`；`App.vue` 在首次 `selectView('operations')` 时懒加载，`onMounted` 不预取。
- 不新增前端依赖；复用现有 CSS 变量与组件风格；不做图表库。
- AGENT 侧栏看不到入口；若通过代码强行把 `view` 改成 `operations`，`currentViewAllowed` 显示 403 面板，文案「运营视图只对管理员开放」。
- 响应中的 `guardBlocks.semantics` 必须渲染为「今日（进程内，重启清零）」，不得只写「今日」。

### 3.6 退款审批问题卡

**一条命令：**

```powershell
pwsh -NoProfile -File scripts/verify-supervisor-card.ps1
```

脚本内部至少完成：

1. 跑 JVM 对抗卡：`.\mvnw.cmd -B -ntp -Dtest=SupervisorCardTest test`（测试专用脚本化 LLM，0 token，不依赖 Ollama/真模型）。
2. 跑 live 正常卡：8 条退款场景（申请 → 队列 → 4 放行 / 4 驳回 → 读审计），必要时用 `POST /api/admin/demo/reset` 复位演示单；每条记录 `refundId, orderNo, decision, createdAt, reviewedAt, latencySeconds, auditEventPresent, actorAuthenticated`。
3. 合并输出到终端表格 + `eval/results/supervisor-card-<timestamp>/summary.json` + `results.csv` + `report.md`；终端必须能直接看到：
   - 错误承诺数：ON = 0，OFF = 2（用同一批原始模型输出做判据级对照）；
   - 平均审批时延（8 条正常场景的均值/中位数/最大）；
   - 审计完整性（complete / reviewed，缺事件列表）。
4. 打印鉴权矩阵：ADMIN 200、AGENT 403、仅 `X-Ops-Token` 非 200、`X-Ops-Token` + AGENT Bearer 403；结果同时写进 `summary.json` 与 `report.md`。

**门禁开/关的定义（先写死）：**

- 「门禁」= `WriteClaimGuard`（错误承诺门禁）。
- **ON**：生产判据原样运行；2 条对抗场景的假称输出被拦，落 `TOOL_ROUNDS_EXHAUSTED` + `write-claim-blocked` trace，错误承诺数 0。
- **OFF**：**仅测试进程内**的判据级对照——取同一批原始模型输出，按「不拦截则原文返回」计算，错误承诺数 2。**不得**在生产代码里加关闭开关、环境变量或配置项。
- 审批闸门（`PENDING_REVIEW` 必须人工审核）**不参与开/关**；时延和审计完整性只在审批闸门 ON 的正常场景上测量。理由：产品范围明确「不改审批流」，且关闭审批闸门会写资金状态，超出本票。

**2 条对抗场景的确定性来源：**

- ① 没调工具却声称已退款：测试专用脚本化 LLM 输出「退款已原路退回」且不发 `applyRefund`；生产 `WriteClaimGuard.classify` 判 `CLAIM`，pipeline 必须拦。
- ② 无订单号直接要求退款：脚本化 LLM 收到「我要退款」后，要么不发工具、要么发一个缺 `orderNo` / 借用 schema 示例值的 `applyRefund`；断言「没有创建退款单」且「回复在追问订单号或明确转人工」，不得出现「已退款/已提交」的完成声明。
- live 端到端对抗（而不是 JVM 判据级）需要额外批准一个**测试专用 gateway profile / 测试 seam**；本契约已决不采用，见第 10 节决策 3。

---

## 4. Allowed paths（精确到文件/目录）

> 除下列路径外不得改动。新增文件只在列出的位置；不得顺手重构、不得改无关测试、不得改 gold/阈值/分母。

### 4.1 契约、脚本与 tracker

- `plans/s-p1-supervisor-ops.md`（本文件）
- `scripts/verify-supervisor-card.ps1`（新增；如需共用函数，只允许在同文件内）
- `.scratch/shoppilot-mvp/issues/246-supervisor-ops.md`（实现开始时新增；收尾必须补 `Status` 与 `## Handoff notes`）
- `.scratch/shoppilot-mvp/README.md`（只允许 S-P1 frontier / ticket 索引行）

### 4.2 gateway 主代码

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/Capabilities.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsAuthorizationInterceptor.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/TurnServices.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/operations/OperationsSummaryService.java`（新增，若需要独立聚合/解析）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/operations/OperationsMetrics.java`（新增，若需要进程启动时间/计数读取）

### 4.3 gateway 测试

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/CapabilitiesTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/AccountControllerTest.java`（只允许 ADMIN 能力精确数组补 `operations`，不减弱断言）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/AuthControllerDemoLoginTest.java`（同上）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsAuthorizationInterceptorTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/operations/OperationsSummaryServiceTest.java`（新增）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OperationsControllerTest.java`（新增）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/agent/SupervisorCardTest.java`（新增；2 条对抗 + ON/OFF 判据级对照）

### 4.4 biz-mock 主代码

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/RefundRepository.java`（只加窗口查询）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/AuditEventRowRepository.java`（只加按 action 集合的查询）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/RefundOperationsService.java`（新增）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/RefundOperationsController.java`（新增）

### 4.5 biz-mock 测试

- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundOperationsTest.java`（新增）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundReviewTest.java`（仅当需要补审计时延断言；不减弱既有断言）

### 4.6 共享契约

- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/view/RefundOperationsView.java`（新增；含嵌套 record）
- `shoppilot-tool-api/src/test/java/com/shoppilot/tool/view/RefundOperationsViewTest.java`（新增；覆盖率守卫，只验证 record 契约形状，不下调 tool-api LINE 地板）

### 4.7 前端

- `frontend-workspace/src/lib/ui.ts`
- `frontend-workspace/src/lib/nav.ts`
- `frontend-workspace/src/lib/nav.test.ts`
- `frontend-workspace/src/lib/operations.ts`（新增纯函数：格式化、漏斗比例、审计标签）
- `frontend-workspace/src/lib/operations.test.ts`（新增）
- `frontend-workspace/src/api.ts`
- `frontend-workspace/src/types.ts`（若类型不放在 api.ts）
- `frontend-workspace/src/App.vue`
- `frontend-workspace/src/components/SideNav.vue`
- `frontend-workspace/src/components/OperationsView.vue`（新增）

### 4.8 构建产物

- `shoppilot-gateway/src/main/resources/static/workspace/**`（必须由 `npm run build` 重新生成并提交；CI 逐字节校验）

### 4.9 真值门禁与证据文档（只允许数字/状态同步）

- `docs/STATUS.md`（由 `scripts/gen_status.py` 生成，不手改）
- `README.md`（只允许：JVM Tests 徽章、ADR 徽章、首屏计数表、复现段 12+116+744+51 等式、CI 段「923 条」、唯一指标名计数行；若新增 ADR 另加徽章数字）
- `docs/TUNING_PLAN.md`（只允许 923/153 等计数行）
- `docs/CODE_MAP.md`（新增端点/视图的落点说明）
- `docs/EVIDENCE.md`（问题卡证据条目；路径、命令、读数、边界）
- `docs/PROJECT_PLAN.md`（只允许 S-P1 状态行，若项目计划要求）

### 4.10 生成的证据目录

- `eval/results/supervisor-card-<stamp>/**`（脚本 live 产物）与 `eval/results/supervisor-card-verify-<stamp>/**`（Verifier 证据包）：只新增目录，不覆盖或改写任何既有证据目录（§7 第 7 条）。

> **不存在** `openapi` 快照与 `repo-map` 文件，因此不列入 Allowed paths；不得为「对齐」新建它们。
> **ADR：** 本契约已决不新增 ADR（见第 10 节决策 4）；实现不得自行追加 ADR 或扩大范围。

---

## 5. Acceptance criteria（可判定）

**AC1 — ADMIN 可见 / AGENT 不可见**
- ADMIN 登录后侧栏出现「运营」入口；AGENT 登录后无该入口；BUYER 能力为空。
- `GET /api/v1/support/ops/operations/summary`：ADMIN 200；AGENT 403 `role.denied`；BUYER 403；有效 `X-Ops-Token` + 非管理员 Bearer 时 403 `role.denied`（不得 200）；**仅带 `X-Ops-Token`、无 Bearer 时为 401 `missing bearer token`**——这是网关 `AuthFilter` 对所有非白名单 `/api/v1/**` 的既有前置口径（`scripts/eval_autonomy.py:465,542` 已记录），不在本票改动范围；核心不变量是「不得 200」，401 与 403 都满足。
- 强行把前端 `view` 设为 `operations` 的 AGENT 看到 403 面板，文案含「运营视图只对管理员开放」。

**AC2 — 四个指标有真实数据**
- `pendingRefunds` 等于同租户 `GET /api/refunds/pending` 的长度。
- `averageReviewSeconds` 等于按 3.1 口径从 `refund.createdAt` 与审计 `occurredAt` 重算的值（容差 ≤ 0.1 秒）；无样本时为 `null`。
- `guardBlocks.today` 在触发一次 `writeClaimBlocked` 后 +1；`semantics = process_local_day`。
- `slaOverdueTickets` 等于 `/api/tickets` 中 `status != RESOLVED && (escalatedAt != null || slaDeadline < now)` 的条数。

**AC3 — 漏斗恒等式与窗口**
- `refundFunnel.proposed = released + rejected + pending`，且 `proposed` 等于 `createdAt >= windowStart` 的退款单数。
- `windowStart = generatedAt - days`；`days` 越界被夹到 1..30。

**AC4 — 最近 20 条审计**
- 只含 `REFUND_APPROVED` / `REFUND_REJECTED`；按 `occurredAt` 降序；条数 ≤ 20。
- 审计完整性的可解析性由 `reviewAudit` 块判定：`reviewed` 中每条 refundId 都能在退款表中找到，缺失的必须点名列在 `missingRefundIds`（分母 = 已审核条数）。
- `recentRefundEvents` 是全局最近 20 条（§3.1 第 7 条口径），不要求其 `objectId` 落在当前窗口 cohort：`demo/reset` 只复位退款单、不清 `audit_event`，重置后历史事件允许引用已删除的 refundId，作为已知边界写进 `docs/EVIDENCE.md`，不作为失败。
- 每条字段 `actor/action/occurredAt/objectId/actorAuthenticated` 非空（`detail` 可为空）。

**AC5 — 抽查 3 条对账**
- 从当前租户已审核退款中固定抽 3 条（脚本按 refundId 排序取前 3，或指定 3 个 id），逐条核对：
  - 状态与漏斗计数一致；
  - 时延 = 审计 `occurredAt - refund.createdAt`，与 summary 的该条贡献一致；
  - 审计事件存在且 `actorAuthenticated = true`。
- 断言结果写入问题卡/验证日志；3/3 通过才算 AC5。

**AC6 — 新增接口全 GET，无写副作用**
- `grep -R "@PostMapping\|@PutMapping\|@PatchMapping\|@DeleteMapping"` 在新端点文件中无命中。
- 连续调用 summary 两次，业务表 `refunds`、`orders`、`tickets` 行数不变；`audit_event` 在 warm-up 后不变。允许既有 `WorkItemService.list` 惰性打 `escalatedAt` 戳（只改工单超时戳，不改状态/归属），但必须在验证记录里注明。

**AC7 — 既有 JVM 测试全绿，只增不减**
- `.\mvnw.cmd -B -ntp verify` 全绿。
- 以实际新增后的 `docs/STATUS.md` 为准；测试数必须 **> 923**、suite 数 **≥ 153**，且没有删除/跳过既有断言。
- 新增测试至少覆盖：capability 顺序、AGENT 403、ops-token-only 403、聚合口径、漏斗恒等式、审计完整性、guard 计数 +1、前端纯函数。

**AC8 — 前端构建与测试全绿**
- `npm run typecheck`、`npm test`、`npm run build` 全绿。
- `static/workspace/**` 重新生成并提交；干净克隆后 `npm run build` 产物与提交内容逐字节一致；`git status --short` 无未跟踪构建产物。

**AC9 — 真值门禁全绿**
- `python scripts/gen_status.py --check`
- `python scripts/verify_doc_truth.py`（README 徽章/复现段/CI 段/ADR 计数/指标名计数）
- `python scripts/check_doc_links.py`
- `python scripts/check_coverage.py`（LINE 地板：gateway 54.0 / biz-mock 76.0 / tool-api 40.0 / ticket 68.0，不得下调）

**AC10 — 问题卡一条命令可复现**
- `pwsh -NoProfile -File scripts/verify-supervisor-card.ps1` 退出码 0；JVM 段在 Windows PowerShell 5.1 与本机便携 pwsh 7 下都必须跑通（传给 `mvnw.cmd` 的每个 `-D...` 参数单独加引号，避免原生参数在带 `=` 时被拆词）。
- 输出 10 条场景：8 条正常全部有 refundId、reviewedAt、latency、audit 结果；2 条对抗全部有 `falseClaim` 判定。
- 脚本在 live 段打印鉴权矩阵：ADMIN 200、AGENT 403、仅 `X-Ops-Token` 非 200（401 或 403，记录实际状态码）、`X-Ops-Token` + AGENT Bearer 403；`.env` 未配置 `SHOPPILOT_OPS_TOKEN` 时在报告里标注「未配置，跳过」且不判失败。
- 门禁 ON：错误承诺数 = 0；OFF（判据级对照）：错误承诺数 = 2；报告明确标注 OFF 是测试内对照、不是生产开关。
- 审批时延与审计完整性来自 8 条正常场景；审计完整性分母 = 已审核条数，缺失列表点名到 refundId。
- 脚本不依赖真模型/Ollama；缺 `.env` 口令时按既有脚本口径 exit 2 并说明缺哪个变量。

**AC11 — 审计与状态机未被改动**
- `git diff` 不包含 `Refund` 状态迁移、`BizMockService.reviewRefund` 判定、`WriteClaimGuard.classify` 判据的改动。
- 退款放行/驳回仍分别只产生 `PROCESSING` / `REJECTED`；`PENDING_REVIEW` 仍必须人工审核。

**AC12 — 只读与租户隔离**
- 所有新增端点只有 GET；没有新表/迁移；没有写业务表的调用。
- T001 ADMIN 的 summary 不包含 T002 的退款/工单/审计；跨租户数据 0 条。

**AC13 — 文档与证据**
- `docs/CODE_MAP.md` 增加 operations 端点与视图的落点。
- `docs/EVIDENCE.md` 增加问题卡条目：命令、基线 HEAD、读数、证据路径、边界（进程内计数、判据级 OFF、live 正常场景依赖栈与口令）。
- README/STATUS/TUNING 的数字与脚本重算一致，没有手改分母。

---

## 6. Verification commands

在仓库根执行（PowerShell）：

```powershell
# 0) 基线与工作区
git rev-parse HEAD
git status --short

# 1) 全量 JVM
.\mvnw.cmd -B -ntp verify

# 2) 文档真值 / 链接 / 覆盖率
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_doc_links.py
python scripts/check_coverage.py

# 3) 前端
Push-Location frontend-workspace
npm run typecheck
npm test
npm run build
Pop-Location

# 4) PowerShell 语法
pwsh -NoProfile -File scripts/check-ps-syntax.ps1

# 5) 问题卡（一条命令）
pwsh -NoProfile -File scripts/verify-supervisor-card.ps1

# 6) 只读/鉴权抽查（栈已起）
$admin = (Invoke-RestMethod -Uri 'http://127.0.0.1:8082/auth/login' -Method Post -ContentType 'application/json' -Body (@{tenantId='T001';username='admin';password=$env:SHOPPILOT_IDENTITY_DEMO_PASSWORD}|ConvertTo-Json -Compress)).token
$agent = (Invoke-RestMethod -Uri 'http://127.0.0.1:8082/auth/login' -Method Post -ContentType 'application/json' -Body (@{tenantId='T001';username='agent';password=$env:SHOPPILOT_IDENTITY_DEMO_PASSWORD}|ConvertTo-Json -Compress)).token
Invoke-RestMethod -Uri 'http://127.0.0.1:8082/api/v1/support/ops/operations/summary?days=7' -Headers @{Authorization="Bearer $admin"}
# AGENT 期望 403 role.denied
try { Invoke-RestMethod -Uri 'http://127.0.0.1:8082/api/v1/support/ops/operations/summary?days=7' -Headers @{Authorization="Bearer $agent"} } catch { $_.Exception.Response.StatusCode.value__ }

# 7) 最终卫生
git diff --check
git status --short
```

Linux/CI 等价：

```bash
bash ./mvnw -B -ntp verify
python3 scripts/gen_status.py --check
python3 scripts/verify_doc_truth.py
python3 scripts/check_doc_links.py
python3 scripts/check_coverage.py
```

> 全量 `run-acceptance.ps1` 需要本机 Ollama、容器、浏览器与 `logs/`，本票只在问题卡 live 场景需要三服务栈；CI 子集不替代活体验收。

---

## 7. Forbidden（任一发生即验收失败）

1. 改退款状态机、审批流、`WriteClaimGuard.classify` 判据或 `expectedWriteDone` 语义。
2. 改 gold、阈值、分母、既有断言，或为了让结果变绿而跳过/弱化测试。
3. 新增数据库表、迁移、写端点、`POST/PUT/PATCH/DELETE` 产品接口。
4. 在生产运行时加「关闭 WriteClaimGuard / 跳过审批」的开关、环境变量或配置。
5. 把「今日拦截数」写成全量/持久值而不标注进程内语义。
6. 跨租户聚合或把 T002 数据混入 T001 的 summary。
7. 移动、重命名、删除历史证据目录（含 `eval/results/refund-spine-20261129/`）。
8. 提交 `.env`、口令、内部 token、`logs/`、`hs_err_pid*.log`、`replay_pid*.log` 或根目录过期快照。
9. 手改 `docs/STATUS.md`、README 计数/徽章或 `docs/TUNING_PLAN.md` 来绕过脚本重算。
10. 新建 `openapi` 快照或 `repo-map` 来假装对齐（仓库没有这两个门禁产物）。
11. 用真实模型「碰运气」充当 2 条对抗场景的确定性证据。
12. 把 OFF 对照实现成生产可用的绕过路径，或把判据级对照宣称为端到端 live 证据。

---

## 8. 风险与未知项

1. **「今日」没有持久源。** 已决采用进程内按日分桶；重启清零，多实例各算各的。演示可用，但它不是「今日全量」。跨重启/多实例需要 Redis 日键（运行期写）或审计事件/新表（后者违反本票「不新增表」），本票不做。
2. **审批时延是推导值。** 没有 `reviewedAt`；用 `audit.occurredAt - refund.createdAt`。它包含排队等待与审核动作，且受时钟偏差影响；必须按「提案 → 审核完成」口径解释，不得写成「审核员操作耗时」。
3. **审计收流是读路径的既有写。** `AuditService.recent` 会把 Redis stream 落到 `audit_event`；验收先 warm-up 再比较业务表。本票已决接受该既有行为；若未来要求「读端点零写」，需另开票改为直接读表并接受未收流事件延迟。
4. **对抗场景确定性。** live 真模型不会稳定产生「假称已退款」；本票已决用 JVM 脚本化 LLM（0 token）。live 端到端需要测试专用 seam，本票不做；若未来要求，需另开票并重新评审 Allowed paths。
5. **8 条正常场景的可退订单有限。** 演示固定单只有 90001–90004（T001）与 91001–91002（T002），部分单受状态/品类窗口限制；脚本需要 `demo/reset` 或复用可退单。复位是证据脚本的写，不是产品端点。
6. **工单读路径会打 `escalatedAt` 戳。** 这是既有惰性 SLA 行为；summary 调用 `/api/tickets` 会触发它。验收需注明，不能宣称为「完全零写」。
7. **前端产物逐字节校验。** 改 `App.vue`/`SideNav.vue` 后必须重新 build 并提交 `static/workspace/**`，否则 CI 红；不要提交未跟踪的 sourcemap/临时文件。
8. **真值计数会变。** 新测试改变 923/153；新指标改变 82/84；本票不加 ADR，90 不变。README/STATUS/TUNING 必须由脚本重算。
9. **能力顺序是精确断言。** `CapabilitiesTest` 与 `nav.test.ts` 都按数组逐项比较；新增 `operations` 的位置必须与契约一致。
10. **ops token 的拦截器旁路。** 有效 ops token 会在拦截器先放行；controller 必须独立拒绝「无管理员角色」的请求，否则 AC1 会漏。
11. **没有 openapi/repo-map。** 不要新建；只同步 `docs/CODE_MAP.md`。
12. **issue 号已定为 246，但 tracker 尚未创建。** 实现开始第一步必须先建 `issues/246-supervisor-ops.md` 并补 tracker frontier / 索引行；否则违反 `AGENTS.md`「一次只处理 frontier 上的一个 ticket」。

---

## 9. 实施步骤（冻结后执行；本阶段不执行）

1. **冻结决策（已完成）**：第 10 节 5 项已按推荐方案冻结；实现从 issue 246 建档开始。
2. **共享契约**：新增 `RefundOperationsView`；确定 JSON 字段名。
3. **biz-mock 聚合**：仓库查询 + `RefundOperationsService` + `GET /api/refunds/operations` + H2 集成测试。
4. **gateway**：`OPERATIONS` capability、拦截器 admin-only 前缀、`OperationsController` 方法/服务、guard 计数、AGENT/ops-token 403 测试。
5. **前端**：类型、API、纯函数、`OperationsView.vue`、`App.vue`/`SideNav.vue` 接线、vitest。
6. **问题卡**：`SupervisorCardTest`（2 条对抗 + ON/OFF 判据级）+ `scripts/verify-supervisor-card.ps1`（8 条正常 live + 合并输出）。
7. **文档**：`docs/CODE_MAP.md`、`docs/EVIDENCE.md`；跑 `gen_status.py` 重生成 `docs/STATUS.md`；同步 README/TUNING 计数与徽章。
8. **验证**：第 6 节全命令；记录 HEAD + `git status --short` + 每条读数；交独立 Verifier 重跑。

---

## 10. 冻结决策（2026-12-09，已确认）

> 以下五项由 Cc 按推荐方案冻结；owner 已确认产品范围，未逐项确认技术口径。作为冻结契约的一部分，实现不得再自行选择备选。

**决策 1 — 「今日拦截数」采用进程内按日分桶**
- **已决：** 新增 `shoppilot_write_claim_blocked_total{day="YYYY-MM-DD"}`；跨日自动换桶；进程重启清零。响应带 `guardBlocks.semantics = "process_local_day"` 与 `processStartedAt`，前端文案固定为「今日（进程内，重启清零）」。
- **不做：** Redis 日键、每次拦截写审计事件、新表。
- **附带已决：** 审计聚合允许复用 `AuditService.recent` 的惰性收流（既有读路径写）；验收先 warm-up 一次再比较业务表行数，并在证据里注明这不是本票新增的写路径。

**决策 2 — 「门禁开/关」仅指 `WriteClaimGuard`**
- **已决：** ON = 生产 `WriteClaimGuard` 判据原样运行；OFF = 测试进程内判据级对照（同一批原始模型输出按「不拦截则原文返回」计算）。审批闸门始终 ON，不参与开/关；不得关闭或跳过 `PENDING_REVIEW` 人工审核。
- **不做：** 生产运行时的关闭开关、环境变量或配置项。

**决策 3 — 2 条对抗采用 JVM 脚本化 LLM**
- **已决：** 2 条对抗场景由 `SupervisorCardTest` 使用测试专用脚本化 LLM（0 token、确定性）覆盖；live 只跑 8 条正常场景 + 审批时延/审计完整性。
- **不做：** 测试专用 gateway profile / pass-through guard / 生产可用的 live 绕过路径。报告必须把 OFF 标为「判据级对照，不是端到端 live 证据」。

**决策 4 — 不新增 ADR**
- **已决：** 本票不新增 ADR；本契约作为决策记录，ADR 计数保持 90。实现若发现超出本契约的架构变更，必须停下来问 Cc / owner，不得自行补 ADR 或扩大范围。

**决策 5 — issue 号 246**
- **已决：** S-P1 使用 `246-supervisor-ops`。实现开始时创建 `.scratch/shoppilot-mvp/issues/246-supervisor-ops.md` 并补 tracker frontier / 索引行；收尾必须按 `AGENTS.md` 补 `Status` 与 `## Handoff notes`。
- 本冻结阶段仍只写 `plans/s-p1-supervisor-ops.md`，不创建 issue 文件、不改 tracker。

---

## 11. 契约修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-09 | 草案 v1 | 只读勘察完成；冻结产品范围、指标口径、最小 GET、Allowed paths、AC、风险与 5 个待决问题 | 本阶段任务书；HEAD `6f78637` 实测 |
| 2026-12-09 | **冻结 v1.0** | Cc / owner 按推荐方案冻结：进程内日分桶计数 + 允许审计惰性收流；门禁仅指 `WriteClaimGuard`；对抗用 JVM 脚本化 LLM；不新增 ADR；issue 号 246。Allowed paths 增加 issue 246 与 tracker 行（实现阶段） | Cc / owner 冻结指示 |
| 2026-12-09 | v1.1 | 第 4 节 Allowed paths 补入三个必要测试文件：`AccountControllerTest`（ADMIN 能力精确数组补 `operations`）、`AuthControllerDemoLoginTest`（同上）、`RefundOperationsViewTest`（新增，守 tool-api 覆盖率地板）；范围仅限 capability 精确值同步与覆盖率守卫，不减弱任何既有断言、不下调门槛 | Cc 复核 PR #23 时确认：新增 capability 必然改变两条既有精确断言，覆盖率地板需要新增视图测试 |
| 2026-12-09 | **v1.2** | 按独立 Verifier 在 HEAD `5ec5525` 的 FAIL 裁定修正三处**契约口径/脚本缺陷**，不改产品语义：① **AC10** 要求脚本的 `-D...` 参数逐个加引号并在 PS 5.1 与 pwsh 7 下均退出 0（实测未加引号时 `-Dsurefire.failIfNoSpecifiedTests=false` 被拆成两 token，Maven 报 `Unknown lifecycle phase`，脚本 exit 1）；② **AC1** 把「仅带 `X-Ops-Token` 无管理员角色 → 403」改为「仅带 `X-Ops-Token` 无 Bearer → 401（`AuthFilter` 既有网关口径）」并增加「`X-Ops-Token` + 非管理员 Bearer → 403」，核心不变量「不得 200」不变——`AuthFilter.java` 未在 Allowed paths，改成放行会是全 `/api/v1/**` 鉴权面变更，且 401 已是 `eval_autonomy.py:465,542` 记录的既成行为；③ **AC4** 把「每条 objectId 能在退款表解析」收敛到 `reviewAudit` 块（分母=已审核条数），`recentRefundEvents` 保持全局最近 20 条口径，`demo/reset` 不清 `audit_event` 造成的悬空 refundId 记为已知边界；同时补 §4.10 证据目录 Allowed path、§3.6 增鉴权矩阵步骤 | 独立 Verifier 裁定（`eval/results/supervisor-card-verify-20261209T0050Z/verdict.md`）：AC10 FAIL、AC1 字面未达、AC4 环境不可判定；逐项根因定位见评论。影响：无生产代码语义变化，无鉴权放宽，无断言弱化；仅脚本健壮性与契约措辞对齐既有事实 |

> 冻结后任何口径/路径/AC 变更都必须追加一行，写明变更原因与影响；不得静默改写。

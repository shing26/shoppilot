# B17-SP 契约：平台审计查询页（SP-5）与租户生命周期 UI（SP-6）

> **状态：已冻结 v1.0（2026-12-15）。owner 裁决 D10-1=A、D10-2=A、D10-3=A、D10-4=A、D10-5=A（全部取推荐，item 207 事件 e3333/e3346）。D10-1=A 即按 ADR 0033 先例新建 ADR 0094 记录 owner 政策覆盖（只新增不改既有结论）；D10-3=A 即 SP-6 不含重发邀请码；D10-5=A 即后端不改 TenantWriteService。实现方按本契约开工。**
> **基线：** `origin/main` = `a4fb143f0a95d66475181f1b88c05472f661e95f`（PR #29 merge「平台建店 → 首管理员 → 登录 → 建席」与 PR #27「知识修订发布即生效 ADR 0092 v1.1」之后）；当前分支 `shing26/b17-sp-recon`，开工时 `git status --short` 为空。
> **实测基线：** 本机 `.\mvnw.cmd -B -ntp verify` 退出 0，四模块 `22 + 155 + 863 + 51 = 1091` tests / 190 suites，0 failures / 0 errors / 0 skipped，耗时 4 分 39 秒；`python scripts/gen_status.py --check` 与 `python scripts/verify_doc_truth.py` 均通过。本文所有行号均在上述 HEAD 上实测。
> **依据：** B15 契约 [`plans/b15-sp-platform-onboarding.md`](b15-sp-platform-onboarding.md) v1.0.5、ADR [`0093`](../docs/adr/0093-platform-onboarding-and-tenant-catalog.md)、票 [`248`](../.scratch/shoppilot-mvp/issues/248-b15-sp-platform-onboarding.md)。
> **已冻结：** 本契约 v1.0 已按 owner 2026-12-15 书面裁决（item 207，D10-1 至 D10-5 全取推荐）冻结；实现方按 §9 顺序开工。

---

## 0. 一句话

让平台运营者用独立平台账号登录后，在同一个 `/platform/` 页面里完成两件已承诺但当前只交付了登录框的事：**查平台审计账本**（SP-5）与**看/建/启停租户**（SP-6）；令牌只留内存，一次性邀请码只显示一次，所有写操作仍走 B15 已冻结的 `/api/v1/support/platform/**`，不新增租户状态语义、不新增平台角色、不碰买家/坐席面。

---

## 1. 背景与范围

### 1.1 为什么是 SP-5 / SP-6

B15-SP（票 248 / ADR 0093）交付了平台身份、平台令牌、租户目录单写源、建店/启停/重发邀请码的后端端点，但产品面只到 **平台账号登录表单**：

- 契约 §3.8 明写平台页「登录后可列店、建店、启停、重发邀请码、看平台审计」（`plans/b15-sp-platform-onboarding.md:302`）。
- AC10 同样写成「可建店/启停/看邀请码/看平台审计」（`plans/b15-sp-platform-onboarding.md:556-557`）。
- 实际页面只有 88 行，登录成功后把令牌放进闭包变量就结束，后续没有任何 API 调用（`shoppilot-gateway/src/main/resources/static/platform/index.html:48-86`；令牌赋值 `:74`，此后只有一句提示 `:77`）。

因此 SP-5/SP-6 不是新架构，而是 **B15 AC10 产品面的补齐**：SP-5 补审计查询，SP-6 补租户生命周期。B15 同时把「平台级审计大屏 UI」列在范围外（`plans/b15-sp-platform-onboarding.md:43`），把「租户删除/改名」列在范围外（`:44`）；本契约尊重这两条，不借 UI 之名扩面。

### 1.2 SP-5 纵切定义（平台审计查询页）

在 `/platform/` 登录后的控制台里增加「审计」页签：

1. 调用既有 `GET /api/v1/support/platform/audit`（`PlatformOperatorController.java:55-64`），展示平台账本 `platform_audit_event` 的最近事件。
2. 过滤条件：`action`、`operator`（具名 actor）、`objectId`（对象 ID，通常是租户号或平台账号 ID）、`limit`（50/100/200）。四个条件按 AND 组合，空值忽略；排序固定为 `occurredAt` 倒序。
3. 表格列：时间、动作、对象类型/对象 ID、操作人 + `actorAuthenticated` 标记、详情。空态、502 错误态、401 回登录三种状态必须可区分。
4. **只读平台账本**。不读租户账本 `audit_event`，不做写入、导出、分页、时间范围查询、图表大屏。

> 与 B15 的差异只在「查询能力」：现有后端只支持 action 或 operator 二选一，且没有 objectId（`PlatformAuditService.java:45-57`）。本契约把组合过滤与 objectId 作为 SP-5 的一部分（§3.4），因为「某租户发生了什么」是审计页的第一现场；不新增表、不改 schema。

### 1.3 SP-6 纵切定义（租户生命周期 UI）

在同一个 `/platform/` 控制台里增加「租户」页签：

1. 调用既有 `GET /api/v1/support/platform/tenants`（`PlatformTenantController.java:41-49`）列出全部租户，含 `DRAFT / ACTIVE / DISABLED`，按租户号排序（后端已排序，`TenantCatalogService.java:49-55`）。
2. 展示租户号、店名、行业域（ECOMMERCE / HOTEL）、状态、QPS 配额、更新时间。
3. 建店表单调用既有 `POST /api/v1/support/platform/tenants`（`PlatformTenantController.java:51-54`）；成功后新租户以 `DRAFT` 出现，并在页面上**只显示一次**首管理员邀请码（服务端只在创建响应里返回，`TenantWriteService.java:74-85`）。
4. 启停调用既有 `POST /api/v1/support/platform/tenants/{tenantId}/status`（`PlatformTenantController.java:62-65`）；页面只暴露三条合法动作：`DRAFT → ACTIVE`（启用）、`ACTIVE → DISABLED`（停用，需二次确认）、`DISABLED → ACTIVE`（启用）。
5. 不做租户删除、改名/改号、员工列表、重发邀请码、平台账号管理。重发邀请码虽有后端端点（`PlatformTenantController.java:68-71`），但缺少「按租户列账号」的平台端点，且当前重发只写租户账本、不写平台账本（见 §2.7 B2），不在本纵切默认范围。

### 1.4 范围内 / 范围外

**范围内（本契约只覆盖这些）：**

- SP-5：平台账本查询页；action/operator/objectId/limit 的 AND 过滤；审计表渲染；空/错/401 状态；只读。
- SP-6：租户列表；建店；首管理员一次性邀请码展示；启用/停用；三条合法动作的 UI 约束；空/错/401 状态。
- 页面壳：登录、登录后控制台、两个页签、退出登录、平台令牌内存保存与 401 清理。
- 为 SP-5 组合过滤所需的窄后端改动（`PlatformAuditEventRowRepository` / `PlatformAuditService` / biz-mock `PlatformAuthController` / 网关 `PlatformOperatorController` / `PlatformAuditClient`）。
- 离线静态内容测试、JVM 过滤测试、活体 Playwright 冒烟、文档真值/证据登记。

**范围外（明确不做）：**

- 平台审计大屏/图表/导出/报表；租户账本查询；跨账本合并视图。
- 租户删除、改名/改号、员工列表、重发邀请码、平台账号管理/自助注册。
- 多店铺租户（1 租户 : N 店铺）、平台作为租户、第四个 `UserRole`、平台 refresh 令牌。
- 真实邮件/短信下发、找回口令、MFA、SSO、跨平台身份统一。
- 退款/审批/工单状态机、`WriteClaimGuard`、资金动作、买家/坐席页面。
- SP-CH（容器渠道连接保存 500）、ADR 措辞同步 item 201、`LogbackRotationTest` issue #30；这三项都是搭车项，不进本契约。
- 新增生产依赖、前端框架迁移、Vite 工程、数据库迁移。

### 1.5 术语与不变量（不得自行改写）

- **租户 = 店铺**；平台是运营方，不是租户（`CONTEXT.md:59-66`）。平台账号表与平台审计表都没有 `tenant_id`（`docs/adr/0093-platform-onboarding-and-tenant-catalog.md`）。
- **平台身份独立于租户身份**：平台令牌 `scope=PLATFORM`、无 `tid`/`cid`；租户令牌在平台前缀上 401，平台令牌在租户路径上 401（`AuthFilter.java:86-94`；`PlatformOnboardingHttpTest.java:191-198`）。
- **角色不是授权层级**：`BUYER / AGENT / ADMIN` 不变；平台运营者不是第四个角色。本契约不新增角色、不改 `Capabilities`。
- **口令/令牌/邀请码红线**：不写 localStorage/sessionStorage/Cookie/URL/日志/审计 detail；邀请码只在创建响应出现一次，库里只存 SHA-256（ADR 0093 / B15 D3）。
- **审计双账本**：平台动作写 `platform_audit_event`，租户内动作写 `audit_event`（`TenantWriteService.java:77-82,106-107`）；本契约只读平台账本。
- **owner 政策**：实现前须 owner 对 §10 书面答复；若 D10-1 判为「新功能面」，按 ADR 0033 先例新建 ADR 0094（只新增，不改 0004/0029/0056/0086/0093 原文）。

---

## 2. 现状勘察（实测，全部带 file:line）

### 2.1 平台路由清单（实测 9 个平台业务端点 + 2 个公开认证端点）

| 方法 | 路径 | 落点 | 现状 |
| --- | --- | --- | --- |
| POST | `/auth/platform-bootstrap` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/PlatformAuthController.java:47` | 仅表空 + `X-Ops-Token` 有效时建首个平台账号；`/auth/` 被 `AuthFilter.java:55` 放行 |
| POST | `/auth/platform/login` | `PlatformAuthController.java:60` | 平台账号口令 → 平台令牌；响应 `token/operatorId/username/scope/expiresInSeconds` |
| GET | `/api/v1/support/platform/tenants` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformTenantController.java:41` | 平台令牌；返回 `catalog.full()`（含 DRAFT/DISABLED）；不可达 502（`:45-47`） |
| POST | `/api/v1/support/platform/tenants` | `PlatformTenantController.java:51` | 建店 + 首管理员 + 邀请码；201 |
| POST | `/api/v1/support/platform/tenants/fail` | `PlatformTenantController.java:57` | B15 事务失败测试缝；不属于 UI |
| POST | `/api/v1/support/platform/tenants/{tenantId}/status` | `PlatformTenantController.java:62` | 只接受 `ACTIVE/DISABLED`；200 |
| POST | `/api/v1/support/platform/tenants/{tenantId}/accounts/{accountId}/activation` | `PlatformTenantController.java:68` | 重发邀请码；当前 UI 不暴露（见 §1.3） |
| GET | `/api/v1/support/platform/operators/me` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformOperatorController.java:35` | 平台账号回读 |
| POST | `/api/v1/support/platform/operators/{id}/status` | `PlatformOperatorController.java:45` | 停用/启用平台账号 |
| POST | `/api/v1/support/platform/operators/{id}/password` | `PlatformOperatorController.java:50` | 改平台口令 |
| GET | `/api/v1/support/platform/audit` | `PlatformOperatorController.java:55` | 平台账本查询；action/operator/limit |
| GET | `/platform`、`/platform/` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StaticEntryController.java:36-39` | 转发到 `/platform/index.html` |

计数口径：`PlatformTenantController` 5 个注解（GET tenants、POST tenants、POST fail、POST status、POST reissue），`PlatformOperatorController` 4 个（GET me、POST status、POST password、GET audit），共 **9 个平台业务端点**；另有 2 个 `/auth/platform-*` 公开认证端点。平台路径的前缀守卫见 `WebMvcConfig.java:28` 与 `PlatformAuthInterceptor.java:53-75`。

### 2.2 页面清单（平台侧只有登录框）

| 入口 | 文件 | 实测状态 |
| --- | --- | --- |
| `/platform` `/platform/` | `shoppilot-gateway/src/main/resources/static/platform/index.html` | **88 行，只有平台账号登录表单**：表单 `:38-44`，内存令牌变量 `:54`，登录 fetch `:60-67`，令牌赋值 `:74`，此后只显示一句成功提示 `:77`，没有任何租户/审计 API 调用 |
| `/` | `shoppilot-gateway/src/main/resources/static/index.html` | 产品首页 + 动态店铺目录；与平台控制台无关 |
| `/workspace/` | `static/workspace/**` | 租户坐席工作台；平台令牌不能进入（`AuthFilter.java:96-100` 只验租户令牌） |
| `/buyer/` | `static/buyer/**` | 买家中心；与平台控制台无关 |
| `/console.html` | `static/console.html` | 调试台；ops/租户面，不是平台面 |
| `/widget/` | `static/widget/**` | 嵌入 widget；与平台控制台无关 |

B15 的证据也承认这一点：`docs/EVIDENCE.md:1116` 写「`/platform` 静态页 … 浏览器人工观察不在脚本内」；前端冒烟只注册了 buyer/workspace/console 三条（`scripts/run-frontend-smokes.mjs:20-24`）；平台演示脚本对审计只做 HTTP 读数（`scripts/verify-platform-onboarding.ps1:264-273`），不驱动页面。

### 2.3 权限闸

1. **验签分流**：`AuthFilter.shouldNotFilter` 把 `/platform` 与 `/platform/` 当匿名静态入口（`AuthFilter.java:59`），`.html/.js/.css/.ico` 也整体放行（`:64`）；`/api/v1/support/platform/**` 走平台分支，只调 `jwtService.verifyPlatform`（`:86-94`），租户令牌在平台路径 401。
2. **拦截器**：`PlatformAuthInterceptor` 注册在 `/api/v1/support/platform/**`（`WebMvcConfig.java:28`）。它要求 `PlatformContext` 存在（`:55-58`），每请求经 `PlatformOperatorClient.operator` 校验 `status=ACTIVE` 且令牌 `pv == passwordVersion`（`:79-89`），结果缓存 5 秒（`:61-68`）；停用/改密后旧令牌最多 5 秒仍可用（`:69-75`）。
3. **页面本身没有服务端门禁**：`/platform/` 是匿名静态页，页面内的「登录后才显示控制台」只是前端视图切换；真正的边界是 API 的 401。因此 **HTML/JS 里不得放任何令牌、口令、邀请码或内部凭证**。
4. **平台侧没有角色/能力枚举**：平台运营者不是 `UserRole`，没有 `Capabilities` 投影；本契约不引入角色系统。平台控制台内的页签对任何已登录平台账号都可见。

### 2.4 审计数据落点

| 事实 | 锚点 |
| --- | --- |
| 平台账本表 `platform_audit_event`，**无 `tenant_id`** | `shoppilot-biz-mock/src/main/resources/db/migration/V16__platform_onboarding_and_tenant_catalog.sql:41-53`；实体 `PlatformAuditEventRow.java:12` |
| 平台账本写入服务，强制具名且 `authenticated=true`，拒收 SYSTEM/未认证 | `PlatformAuditService.java:32-42` |
| 平台账本动作常量（7 个平台动作） | `AuditActions.java:42-48` |
| 建店/启停双写租户账本 + 平台账本 | `TenantWriteService.java:77-82`（建店：TENANT_CREATED、IDENTITY_ACCOUNT_CREATED、PLATFORM_TENANT_CREATED）；`:102-107`（启停：TENANT_ACTIVATED/DISABLED、PLATFORM_TENANT_ACTIVATED/DISABLED） |
| 平台账号 bootstrap/login/启停/改密写平台账本 | `PlatformOperatorService.java:66,94,119,131` |
| 读取链路 | 网关 `GET /api/v1/support/platform/audit`（`PlatformOperatorController.java:55-64`）→ `PlatformAuditClient.recent`（`PlatformAuditClient.java:34-57`）→ biz-mock `GET /api/platform/audit`（`PlatformAuthController.java:98-103`）→ `PlatformAuditService.recent`（`PlatformAuditService.java:45-57`）→ `PlatformAuditEventRowRepository.java:11-15` |
| 当前查询能力 | 只有 `action` 或 `operator` 二选一（`PlatformAuditService.java:47-54`）；无 `objectId`/时间范围/分页；`limit` 上限 200（`:46`） |
| 租户账本 | `audit_event` 由 `AuditController` 暴露在 `/api/audit`（`AuditController.java:23-47`）；平台令牌不能读它（`AuthFilter.java:86-94` 只对平台前缀认平台令牌，其余路径只认租户令牌） |
| 当前消费者 | 只有演示脚本（`verify-platform-onboarding.ps1:264-273`）与网关单测（`PlatformOperatorControllerTest.java:104-117`）；没有页面 |

**重要限制：** 平台审计是「当前库里的账本」，不是历史归档。演示档 H2 内存库重启即清空；PostgreSQL 档才随库持久。页面文案必须写「当前账本 / 最近 N 条」，不得暗示可查全量历史。

### 2.5 租户状态字段与当前转换

| 事实 | 锚点 |
| --- | --- |
| 状态常量 `DRAFT/ACTIVE/DISABLED`；行业域 `ECOMMERCE/HOTEL` | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/Tenant.java:15-19` |
| V16 给 `tenants` 加 `status/domain/business/guarantees/updated_at`，默认 ACTIVE/ECOMMERCE，T004 回填 HOTEL | `V16__platform_onboarding_and_tenant_catalog.sql:9-14` |
| 建店固定写 `DRAFT`，同一事务建首 ADMIN + 邀请码 | `TenantWriteService.java:55-85`；DRAFT `:66`；邀请码 `:74`；平台审计 `:81-82` |
| 改状态只允许 `ACTIVE/DISABLED`；不校验当前状态，`DRAFT` 也可直接改 `DISABLED` | `TenantWriteService.java:89-100`；校验 `:91-93`；`tenant.setStatus` `Tenant.java:71-74` |
| 租户不存在时抛 `IllegalArgumentException("租户不存在")`，网关映射 400 而非 404 | `TenantWriteService.java:99`；`PlatformTenantController.java:73-84`（非 0 状态按下游 status 原样返回） |
| 平台列表含全部状态，按 id 排序，无 `activation` | `TenantCatalogService.java:49-55` |
| 公共目录只含 ACTIVE 三格 | `TenantCatalogService.java:41-45` |
| 店铺资料非 ACTIVE → 404 | `TenantCatalogService.java:59-63` |
| 创建响应 `TenantView` 含 `activation`（username/code/expiresAt） | `TenantView.java:8-14`；`TenantWriteService.java:84-85` |
| 重发邀请码路径 | 网关 `PlatformTenantController.java:68-71` → `TenantAdminClient.platformReissue` `:88` → biz-mock `TenantAdminController.java:134-145` → `AccountActivationService.reissueActivation` `:154-160` |
| 平台**没有**按租户列账号的端点 | 租户侧有 `GET /auth/accounts`（`AccountController.java:287-301`），但走租户令牌；平台前缀下不存在对应读取端点。UI 无法在页面刷新后拿到 `accountId` 来重发邀请码 |

### 2.6 验证基线与缺口

- 当前 JVM：`docs/STATUS.md:8` 为 **1091 tests / 190 suites**；本机实测 `mvn verify` 四模块 `22 + 155 + 863 + 51 = 1091`，0 失败，4 分 39 秒。README/`TUNING_PLAN` 同数字由 `scripts/verify_doc_truth.py` 守（`README.md:45`、`docs/TUNING_PLAN.md:19`）。
- 平台相关既有测试：`PlatformOnboardingHttpTest`（完整 HTTP 链，`:106-188`；租户令牌拒绝 `:191-198`）、`PlatformTenantControllerTest`、`PlatformOperatorControllerTest`（审计 200/502 `:104-129`）、`AuditTenantLifecycleTest`（双账本 `:50-70`）、`PlatformAuditServiceTest`、`StaticEntryExemptionTest`（只测入口放行 `:46-49`）。
- **缺口**：没有任何测试读取 `static/platform/index.html` 的内容语义；没有 Playwright 平台控制台冒烟；`run-frontend-smokes.mjs` 只列 buyer/workspace/console（`:20-24`）。因此 B15 AC10 的「可建店/启停/看邀请码/看平台审计」在机器上没有被守住。

### 2.7 实现阻塞与默认降级

| 编号 | 现状/阻塞 | 默认处置（本草案） |
| --- | --- | --- |
| B1 | 平台审计查询只支持 action 或 operator 二选一，无 objectId（`PlatformAuditService.java:47-54`） | SP-5 增加组合过滤与 objectId（§3.4）；只改查询，不改表/迁移/写入 |
| B2 | 重发邀请码缺少「平台按租户列账号」端点；且重发只写租户账本 `audit_event`（`AccountActivationWriteService.java:66`），不写平台账本 | **SP-6 默认不做重发**；登记为后续票。若 owner 选 D10-3-B，再扩平台账号列表端点与平台账本事件，并追加 Allowed paths |
| B3 | 租户不存在时改状态返回 400（`TenantWriteService.java:99` + `PlatformTenantController.java:81-83`），不是 404 | UI 只显示服务端 `message`，不把 400/404 当契约分支；不改后端状态码 |
| B4 | 平台令牌只存内存，刷新页面即回登录（`static/platform/index.html:54`） | 接受并写进 AC；不做 localStorage/Cookie 持久化 |
| B5 | 审计无分页/时间范围，只能取最近 ≤200 条（`PlatformAuditService.java:46`） | 页面明确写「最近 N 条」；最大 200；不做翻页/时间范围 |
| B6 | 平台页匿名可加载，页面视图切换不是权限边界（`AuthFilter.java:59`） | 所有授权仍由 API 401/403 决定；页面不渲染任何秘密；静态测试断言无令牌落盘 |
| B7 | 平台页没有构建工程，只有手写 HTML | 采用无构建的静态 ES module（`index.html` + `app.js` + `platform.css`）；不新增 npm 依赖，见 D10-4 |
| B8 | 活体冒烟需要网关 + biz-mock + 平台凭证 + Playwright；CI 子集不跑浏览器 | 离线用 JVM 静态内容测试 + 过滤测试；活体冒烟在 §6 单独执行，缺前置明确 exit 2，不冒充通过 |
| B9 | H2 演示档重启清空平台账本 | 页面/证据写明「当前账本」；不承诺历史归档 |

---

## 3. 方案（契约行为）

### 3.1 页面架构（单页、无构建、无新依赖）

`/platform/` 保持匿名静态入口，由一个手写页面壳承载两个视图：

- `shoppilot-gateway/src/main/resources/static/platform/index.html`：登录视图 + 控制台视图的骨架；引用同目录 `platform.css` 与 `app.js`（`<script type="module" src="/platform/app.js"></script>`）。
- `shoppilot-gateway/src/main/resources/static/platform/app.js`：所有交互与 API 调用；模块顶层闭包保存 `platformToken`，不导出、不挂 `window`。
- `shoppilot-gateway/src/main/resources/static/platform/platform.css`：平台控制台样式；沿用现有平台页的 `paper/panel/ink/accent` 色板，不引入 UI 框架。

**视图切换：**

- 未登录：只显示登录卡片（账号、口令、提交按钮、状态行）。
- 登录成功：隐藏登录卡片，显示控制台壳（顶部：产品名、当前平台账号名、退出登录；页签：租户 / 审计；内容区）。
- 退出登录：清空内存令牌、清空两个视图的数据与一次性邀请码、回到登录卡片；不发服务端请求（平台令牌无状态，服务端无 logout 端点）。
- 页签用按钮切换，不依赖 URL/hash 保存状态；刷新页面回到登录卡片是预期行为（令牌不持久化）。

**为什么不做独立 `/platform/audit.html`：** 平台令牌只存内存，跨页面跳转会丢失令牌，用户必须重新登录；单页两个页签是唯一不需要持久化令牌的形态。

### 3.2 会话与错误处理（所有 API 共用）

`app.js` 内统一 `platformApi(path, options)`：

1. 请求头 `Authorization: Bearer <memory token>`；`Content-Type: application/json`（有 body 时）。
2. 响应先读文本，再尝试 JSON；空体/非 JSON 时保留 HTTP 状态。
3. **401**：清空令牌、关闭控制台、回登录卡片，消息固定为「平台会话已失效，请重新登录」；**不自动重试**，不弹浏览器原生 alert。
4. **502** 或其他 5xx：在对应视图显示「平台服务不可达：<message>」+「重试」按钮；若已有上一次成功数据，保留数据并显示顶部错误条，不清空旧数据。
5. **网络错误（fetch reject）**：状态视为 0，显示「无法连接网关，请稍后重试」。
6. **400/409/404**：显示服务端 `message`（没有则显示 `HTTP <status>`）；建店表单保留用户输入；不插入乐观行。
7. 所有请求期间禁用对应提交/操作按钮，防重复提交；成功后恢复。

### 3.3 SP-5 审计查询视图

**控件：**

- 动作：`<input id="audit-action" list="audit-actions">` + `<datalist>`，候选为 7 个已知平台动作（`AuditActions.java:42-48`）：`PLATFORM_OPERATOR_BOOTSTRAPPED`、`PLATFORM_LOGIN_SUCCEEDED`、`PLATFORM_OPERATOR_STATUS_CHANGED`、`PLATFORM_OPERATOR_PASSWORD_CHANGED`、`PLATFORM_TENANT_CREATED`、`PLATFORM_TENANT_ACTIVATED`、`PLATFORM_TENANT_DISABLED`；允许自由输入，服务端精确匹配。
- 操作人：文本输入，精确匹配 `actor`。
- 对象 ID：文本输入，精确匹配 `object_id`（租户号/平台账号 ID）。
- 条数：`50 / 100 / 200`，默认 50。
- 按钮：`查询`、`重置`（清空四个条件并按默认值重查）。

**查询：**

- 使用 `URLSearchParams` 只拼接非空参数，值经浏览器自动编码；不得把令牌拼进 URL。
- 请求 `GET /api/v1/support/platform/audit?<params>`；后端按 `occurredAt` 倒序返回。
- 首次进入审计页签、点击查询、点击重试、登录成功后首次打开该页签时各触发一次。

**表格：**

| 列 | 渲染 |
| --- | --- |
| 时间 | `occurredAt` 转本地 `zh-CN` 文本；`title` 保留原始 ISO；非法值显示原文 |
| 动作 | `action` 原样等宽字体 |
| 对象 | `objectType` + `objectId`（两行或 `type / id`） |
| 操作人 | `actor`；`actorAuthenticated === true` 显示「已认证」，否则显示 `未认证` 警示徽标 |
| 详情 | `detail` 原样文本；空值显示 `—`；长文本可换行，不用 HTML 注入 |

**状态：**

- 加载中：表格区域显示「加载中…」，按钮禁用。
- 成功且空：显示「当前筛选下暂无审计事件」。
- 502/5xx：显示错误条 + 重试；首次加载失败时表格区显示错误态。
- 401：回登录（§3.2）。
- 页面标题/说明必须写「平台审计账本 · 最近 N 条」，不得写「全部历史」。

### 3.4 SP-5 后端过滤扩展（窄改动）

目标：`GET /api/v1/support/platform/audit` 支持 `action`、`operator`、`objectId`、`limit` 的 AND 组合，空值忽略，`limit` 仍限制 1..200。

**biz-mock：**

- `PlatformAuditEventRowRepository.java`：新增一个 `@Query` 方法（名称如 `search`），用 `(:action is null or r.action = :action)`、`(:actor is null or r.actor = :actor)`、`(:objectId is null or r.objectId = :objectId)` + `order by r.occurredAt desc`。保留现有三个派生查询方法不动（既有测试/调用仍可用）。
- `PlatformAuditService.java`：新增 `recent(action, operator, objectId, limit)`；先把空白归一为 `null`，再调用 `search`；保留三参 `recent(action, operator, limit)` 作为委托重载（传 `null` objectId），避免破坏既有调用；返回映射不变。
- `PlatformAuthController.java:98-103`：新增 `@RequestParam(required = false) String objectId`，传给四参 `recent`。

**网关：**

- `PlatformAuditClient.java`：新增 `recent(action, operator, objectId, limit)`；URL 编码三个字符串参数；保留三参重载委托四参。下游非 2xx 仍抛 `TenantCatalogClient.Unavailable`，由控制器回 502。
- `PlatformOperatorController.java:55-64`：新增 `@RequestParam(required = false) String objectId`；若 `objectId` 非空调用四参，否则调用三参（这样既有 Mockito 对三参的 stub 不会被无谓打断）；`RuntimeException` 仍统一回 502 `downstream_unreachable`。

**不做的：** 不改 `platform_audit_event` 表/索引；不加时间范围参数；不加 offset/cursor 分页；不改写入路径；不改 `PlatformAuditView` 字段。

### 3.5 SP-6 租户列表 / 建店 / 启停

**列表：**

- 请求 `GET /api/v1/support/platform/tenants`；成功后按响应顺序渲染（后端已按 id 排序）。
- 列：租户号、店名、行业域（`ECOMMERCE`→「电商」、`HOTEL`→「酒店」，未知值原样）、状态徽标（`DRAFT`→「草稿」、`ACTIVE`→「已启用」、`DISABLED`→「已停用」）、QPS、更新时间（本地化；空显示 `—`）、操作。
- 操作列按状态：
  - `DRAFT`：只显示「启用」。
  - `ACTIVE`：只显示「停用」；点击后先显示二次确认（文案含「停用后首页/买家端不再可见」），确认后才发请求。
  - `DISABLED`：只显示「启用」。
- 不在页面上提供 `DRAFT → DISABLED`、同状态重复提交、删除、改名。
- 状态变更成功：用响应 `TenantView` 更新该行，再重新拉一次列表（后端写后主动失效目录缓存，`TenantAdminClient.java:49-68`），确保与 5 秒 TTL 一致。
- 失败：保留原行与状态，显示服务端 `message`；502 显示重试；401 回登录。

**建店表单：**

| 字段 | 约束（前端提示 + 服务端最终裁决） |
| --- | --- |
| 租户号 `tenantId` | 必填；`^T[0-9]{3,6}$`（`TenantCatalogService.java:29,116-118`）；重复 → 409 `tenant.exists` |
| 店名 `name` | 必填；trim 后 1..64（`TenantCatalogService.java:119-121`） |
| 行业域 `domain` | 必选 `ECOMMERCE` / `HOTEL`（`:122-125`） |
| 配额 `rateLimitQps` | 整数 1..10000（`:126-128`） |
| 首管理员用户名 `adminUsername` | 必填；trim 后 1..64（`:129-132`） |
| 首管理员展示名 `adminDisplayName` | 可空；空时服务端用用户名（`TenantWriteService.java:72-73`） |

- 提交 `POST /api/v1/support/platform/tenants`，body 为上述六个字段。
- 201 成功：
  1. 从响应读取 `tenantId`、`status`（应为 `DRAFT`）、`activation.username/code/expiresAt`。
  2. 显示一次性邀请码面板：首管理员用户名、邀请码（等宽字体、可复制）、过期时间、醒目提示「只显示一次，关闭后无法再次查看；如需重发请使用 API/后续票」。
  3. 清空表单；重新拉列表，新租户以 DRAFT 出现。
  4. 邀请码只保存在内存变量与当前 DOM 中；用户点击「我已保存」后清空变量并移除 DOM；切换页签/退出登录也清空。
- 400/409/502：显示服务端 `message`，保留表单值，不添加行；按钮恢复可用。
- 前端校验只做即时提示；提交仍以服务端结果为准，不绕过服务端校验。

### 3.6 一次性邀请码的边界

- 只在 `POST /tenants` 的 201 响应中出现（`TenantView.activation`，`TenantView.java:8-14`；`TenantWriteService.java:84-85`）。
- 不写入 `localStorage/sessionStorage/Cookie/URL/history/console.log`；不写进任何审计 detail（服务端已保证，页面也不得转存）。
- 列表接口没有邀请码（`TenantCatalogService.java:49-55` 传 `activation=null`），页面不得尝试从列表恢复。
- 关闭面板后，页面不提供「再次查看」；如需重发，走 §1.3 明确排除的后续票。

### 3.7 安全、可访问性与诚实性

- **XSS：** 所有来自 API 的字符串（店名、detail、actor、action、objectId）用 `textContent` 或 DOM `createElement` 写入；禁止把服务端数据拼进 `innerHTML`。静态测试断言 `app.js` 不含 `innerHTML =` 的服务器数据拼接（允许清空容器时 `innerHTML = ''`，但本契约建议统一用 `replaceChildren()`）。
- **秘密：** 页面源码、测试 fixture、证据文件不得出现真实令牌/口令/邀请码；活体脚本从 env 读取，输出前脱敏，缺变量 exit 2 并点名变量。
- **可访问性：** 表单 `label for`；状态行 `role="status" aria-live="polite"`；表格有 `<caption>`；按钮有明确文本；确认对话框有可聚焦的取消/确认；色标之外同时有文字（不只靠颜色区分状态）。
- **诚实性：** 审计页写「最近 N 条 / 当前账本」；不写「全量」「永久」「实时监控」；平台服务不可达时明确说不可达，不展示伪造空数据；建店失败不显示成功。

### 3.8 本契约明确不做

不做租户账本查询、审计导出、图表、分页、时间范围、租户删除/改名、员工列表、重发邀请码、平台账号管理、通知下发、多店铺、平台作为租户、新角色、新迁移、新依赖、前端框架迁移。

---

## 4. Allowed paths（精确到文件；实现轮只允许这些）

> 路径以仓库根为基准。未列出的主代码/测试/配置一律不许改。实现轮若确需新增测试文件，先在本契约追加路径并重新冻结。

### 4.1 契约 / tracker / ADR / 文档

- `plans/b17-sp-audit-tenant.md`（本文件；实现轮在 §11 追加修订记录）
- `.scratch/shoppilot-mvp/issues/249-b17-sp-audit-tenant-console.md`（新建票；当前最高 248）
- `.scratch/shoppilot-mvp/README.md`（frontier 状态）
- `docs/adr/0094-platform-console-audit-and-tenant-ui.md`（**仅当 D10-1 选 B 时新建**；只新增，不改 0004/0029/0056/0086/0093 原文）
- `docs/EVIDENCE.md`（登记 SP-5/SP-6 证据与复跑命令）
- `docs/CODE_MAP.md`（平台控制台、审计过滤、租户 UI 落点）
- `docs/STATUS.md`（由 `python scripts/gen_status.py` 生成，不手改数字）
- `docs/TUNING_PLAN.md`（仅 `verify_doc_truth.py` 要求的 JVM 数字同步）
- `README.md`（仅测试数/套件数/状态同步）
- `docs/PROJECT_PLAN.md`（仅当前方向/本轮状态同步）

### 4.2 平台静态页（无构建）

- `shoppilot-gateway/src/main/resources/static/platform/index.html`（改造：登录 + 控制台骨架）
- `shoppilot-gateway/src/main/resources/static/platform/app.js`（新：全部交互与 API 调用）
- `shoppilot-gateway/src/main/resources/static/platform/platform.css`（新：平台控制台样式）

### 4.3 SP-5 窄后端改动

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/PlatformAuditEventRowRepository.java`（只加 `search` 查询；既有方法不动）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/PlatformAuditService.java`（加四参 `recent`；三参委托）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/PlatformAuthController.java`（加 `objectId` 参数）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/PlatformAuditClient.java`（加四参 `recent`；三参委托）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformOperatorController.java`（加 `objectId` 参数；其余不变）

### 4.4 测试

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformConsoleStaticTest.java`（新：读取静态页/模块，断言视图、端点、无令牌落盘、无危险 HTML 拼接、一次性邀请码区域）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformOperatorControllerTest.java`（只加审计过滤转发/502 断言；既有断言不动）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/StaticEntryExemptionTest.java`（只加 `/platform/app.js`、`/platform/platform.css` 断言；既有断言不动）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformAuditServiceTest.java`（只加组合过滤/objectId 断言；既有断言不动）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformAuthControllerTest.java`（只加 `objectId` 透传断言；既有断言不动）

### 4.5 活体冒烟

- `scripts/verify-platform-console.mjs`（新：Playwright 平台控制台冒烟；不注册进 `run-frontend-smokes.mjs`，避免三条既有冒烟被平台凭证绑架）
- `scripts/run-acceptance.ps1`（**仅当 D10-5 追加为验收步骤时改**；默认不改）

### 4.6 明确不允许（即使看起来相关）

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AuthFilter.java`、`web/PlatformAuthInterceptor.java`、`config/WebMvcConfig.java`、`identity/PlatformContext.java`、`identity/JwtService.java`（平台身份/令牌/守卫已冻结）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformTenantController.java`、`tenant/TenantAdminClient.java`、`tenant/TenantCatalogClient.java`（SP-6 复用现有端点，不改）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/TenantCatalogService.java`、`TenantWriteService.java`、`domain/Tenant.java`、`web/TenantAdminController.java`、`AccountActivationService.java`、`AccountActivationWriteService.java`（租户状态语义/邀请码/审计写入不改）
- `shoppilot-gateway/src/main/resources/static/index.html`、`console.html`、`workspace/**`、`buyer/**`、`widget/**`
- `frontend-workspace/**`、`frontend-buyer/**`、`frontend-shared/**`、根 `package.json`、任何 lockfile
- `pom.xml`、Maven 依赖、npm 依赖
- `shoppilot-biz-mock/src/main/resources/db/migration/**`、`db/migration-postgresql/**`（无 schema 变更）
- `CONTEXT.md`（既有「平台」「平台账号」「平台令牌」「一次性邀请码」「店铺目录」词条已够用；不改写定义）
- `docs/adr/0004-*`、`0029-*`、`0056-*`、`0086-*`、`0093-*`（结论原文一字不动）
- `docs/contracts/**`、`knowledge/**`、`.gitattributes`、`docker-compose.yml`、`config/channels.json`、`channel/**`
- 退款状态机、`WriteClaimGuard`、gold、阈值、指标分母、`judge()`、覆盖率地板
- 历史证据目录（`eval/results/**` 既有目录、`loadtest/results/**`、`docs/` 既有报告）不得移动/重命名/删除
- `.env`、密钥、真实令牌、邀请码、口令哈希、本机日志、崩溃日志、`target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/`
- ADR 措辞同步 item 201、`LogbackRotationTest` issue #30（搭车项，不进本契约）

---

## 5. Acceptance criteria（编号，可执行验证或明确 file:line 锚点）

### AC1 — 基线与工作区
- `git rev-parse HEAD` 记录实现轮 HEAD；基线 SHA `a4fb143f0a95d66475181f1b88c05472f661e95f` 与本文一致。
- 开工时 `git status --short` 只允许出现 §4 清单内改动；`git diff --check` 无输出。
- 验证：§6.1。

### AC2 — 平台控制台壳与内存令牌
- `/platform/` 匿名加载；未登录只显示登录卡片；平台账号口令登录成功后显示控制台壳（顶部账号名、退出登录、租户/审计页签）。
- 登录响应里的 `token` 只保存在 `app.js` 模块闭包；页面源码与运行期均不写 `localStorage`、`sessionStorage`、`document.cookie`、URL/hash。
- 退出登录清空令牌、数据与一次性邀请码并回登录卡片；刷新页面回登录卡片。
- 验证：`PlatformConsoleStaticTest` 断言 `app.js` 无 `localStorage/sessionStorage/document.cookie`、无令牌注入 URL；活体冒烟 §6.7 断言 `page.evaluate` 中无平台令牌键、`page.url()` 不含令牌、刷新后回登录。

### AC3 — 401 统一回登录
- 任一平台 API 返回 401 时，页面清空令牌、关闭控制台、显示「平台会话已失效，请重新登录」；不自动重试、不弹原生 alert、不保留旧数据可操作状态。
- 验证：活体冒烟用 `page.route` 对 `**/api/v1/support/platform/tenants` 返回 401，断言登录卡片重新出现且消息可见；静态测试断言不存在刷新令牌/自动重登逻辑。

### AC4 — SP-5 默认查询与渲染
- 进入审计页签默认请求 `GET /api/v1/support/platform/audit?limit=50`；表格按时间倒序显示 `occurredAt/action/objectType/objectId/actor/actorAuthenticated/detail`。
- `actorAuthenticated=true` 显示「已认证」；`false` 显示「未认证」警示。
- 空结果显示「当前筛选下暂无审计事件」；首次加载失败显示错误态 + 重试。
- 验证：活体冒烟登录后断言至少一行 `PLATFORM_LOGIN_SUCCEEDED`，且 actor 为当前平台账号、认证标记为已认证；`PlatformConsoleStaticTest` 断言表格列与状态文案存在。

### AC5 — SP-5 组合过滤与 objectId（后端可执行）
- `GET /api/v1/support/platform/audit?action=PLATFORM_TENANT_CREATED&operator=<name>&objectId=<tenantId>&limit=50` 只返回同时满足三个条件的行；空参数被忽略；`limit` 仍被夹在 1..200。
- `objectId` 精确匹配 `object_id`；`operator` 精确匹配 `actor`；`action` 精确匹配 `action`；排序 `occurredAt` 倒序。
- 验证：`PlatformAuditServiceTest` 新增组合过滤/objectId 用例；`PlatformOperatorControllerTest` 新增参数透传用例；§6.3 定向命令全绿。

### AC6 — SP-5 错误与诚实性
- 审计接口 502 时页面显示「平台服务不可达」+ 重试；若已有数据，保留旧数据并显示错误条；不把不可达显示成「暂无数据」。
- 页面文案包含「最近 N 条 / 当前账本」，不出现「全量」「永久」「实时监控」。
- 验证：活体冒烟对审计端点 route 502，断言错误条与重试按钮；静态测试断言诚实性文案/无「全量历史」。

### AC7 — SP-6 租户列表
- `GET /api/v1/support/platform/tenants` 成功后显示全部租户；`DRAFT/ACTIVE/DISABLED` 均有中文徽标与文字，不只靠颜色；显示店名、行业域、QPS、更新时间。
- 502 显示错误 + 重试；401 回登录；空列表显示「暂无租户」。
- 验证：活体冒烟创建/启停后断言三行状态；静态测试断言列与空/错状态元素。

### AC8 — SP-6 建店与一次性邀请码
- 合法输入 201：新租户以 `DRAFT` 出现在列表；一次性邀请码面板显示 `activation.username`、`activation.code`、`activation.expiresAt`；租户号/店名/域/QPS 与服务端响应一致。
- 邀请码只在当前 DOM/内存；点击「我已保存」后 DOM 不再包含该码，`localStorage/sessionStorage/Cookie/URL` 不含该码；列表响应不含该码。
- 表单校验与服务端一致：租户号 `^T[0-9]{3,6}$`、店名 1..64、domain 两值、QPS 1..10000、adminUsername 1..64。
- 验证：活体冒烟创建唯一租户并检查响应/DOM/存储；`PlatformConsoleStaticTest` 断言表单字段、一次性面板与无持久化关键字。

### AC9 — SP-6 建店失败分支
- 400/409/502 时显示服务端 `message`（无 message 时显示 HTTP 状态）；保留表单输入；列表不新增半成品行；按钮恢复。
- 重复租户号必须命中 409 `tenant.exists`（`TenantAdminController.java:64-75`）。
- 验证：活体冒烟对同一 tenantId 提交两次，断言第二次 409 且提示可见、行数不变；可用 route 502 断言错误文案。

### AC10 — SP-6 状态动作与二次确认
- `DRAFT` 行只出现「启用」；`ACTIVE` 行只出现「停用」；`DISABLED` 行只出现「启用」；不出现删除/改名/重发。
- 点击「停用」先显示二次确认（文案含买家端不可见），取消不发请求，确认后才 `POST .../status {"status":"DISABLED"}`。
- 成功后行状态更新为 `DISABLED`，随后列表重拉；失败保留原状态与行，显示 message；401 回登录。
- 验证：活体冒烟对 DRAFT→ACTIVE→DISABLED→ACTIVE 四步断言按钮与状态；route 500/502 断言失败不改行；`PlatformConsoleStaticTest` 断言不存在删除/改名/重发文案。

### AC11 — 安全与秘密
- 页面/测试/证据不含真实令牌、口令、邀请码；活体脚本从 env 读取并在输出前脱敏，缺变量 exit 2 并点名变量。
- 生产静态资源中无 `X-Ops-Token`、`X-Platform-Operator`、`X-Actor` 注入；平台 API 只用 `Authorization: Bearer`。
- 服务端数据只用 `textContent`/DOM 创建写入；`app.js` 不把 API 字符串拼进 `innerHTML`。
- 验证：`PlatformConsoleStaticTest` grep 断言；`git diff` 与证据复扫；活体脚本 stdout 不含口令/令牌/邀请码。

### AC12 — 静态入口与平台边界回归
- `/platform/`、`/platform/index.html`、`/platform/app.js`、`/platform/platform.css` 匿名可加载；`StaticEntryExemptionTest` 新增这四个断言（只加，不改既有）。
- 平台业务端点仍只认平台令牌：租户 JWT → 401；平台令牌打 `/api/v1/support/ops/**` → 401/403；无令牌 → 401。
- 验证：`StaticEntryExemptionTest`、`PlatformOnboardingHttpTest`、`AuthFilterPlatformTest`、`PlatformAuthInterceptorTest` 全绿。

### AC13 — 全量回归与文档真值
- `.\mvnw.cmd -B -ntp verify` 退出 0；测试数 **> 1091**（只增不减），0 failures/errors/skipped；新增测试均在 §4.4。
- `python scripts/gen_status.py --check`、`verify_doc_truth.py`、`check_coverage.py`、`check_doc_links.py`、`verify_onepager.py` 全部 exit 0；`docs/STATUS.md`、`README.md`、`docs/TUNING_PLAN.md` 数字同步由脚本/门禁证明。
- 验证：§6.2、§6.4。

### AC14 — 活体平台控制台冒烟
- `scripts/verify-platform-console.mjs` 在网关 + biz-mock + 平台凭证 + Playwright 可用时 exit 0；覆盖 AC2/AC3/AC4/AC6/AC7/AC8/AC9/AC10 的浏览器路径；缺 env/browser 时 exit 2 并点名，不写 PASS。
- 脚本不驱动模型、不依赖 Ollama；只走 `/platform/` 与 `/api/v1/support/platform/**`。
- 验证：§6.7。

### AC15 — 证据与交接
- `docs/EVIDENCE.md` 新增 SP-5/SP-6 条目：HEAD、`git status --short`、命令、读数、证据目录、未达成项；不移动既有历史证据。
- 新票 `249` 写 `Status` 与 `## Handoff notes`（关键决策、验证落点、三个现场追问）。
- `docs/CODE_MAP.md` 更新平台控制台/审计过滤/租户 UI 落点。
- 验证：`git diff --check`、文档链接门禁、人工核对 EVIDENCE/票面。

---

## 6. Verification commands

> 全部在仓库根执行；Windows PowerShell 7 为主，Linux/CI 用 `bash ./mvnw` 等价。每条记录完整输出与退出码；Verifier 必须亲跑，实现方自评不算证据。

### 6.1 基线与工作区

```powershell
git fetch origin
git rev-parse HEAD
git rev-parse origin/main
git status --short
git diff --check
```

期望：记录 HEAD；实现轮 `git status --short` 只出现 §4 清单；`git diff --check` 无输出。

### 6.2 全量 JVM

```powershell
.\mvnw.cmd -B -ntp verify
```

期望：exit 0；`tests > 1091`、`suites > 190`（只增不减）、0 failures / 0 errors / 0 skipped。当前基线实测 1091/190、4 分 39 秒；实现轮数字以 `docs/STATUS.md` 为准。

### 6.3 定向测试

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test "-Dtest=PlatformConsoleStaticTest,PlatformOperatorControllerTest,PlatformTenantControllerTest,StaticEntryExemptionTest,PlatformOnboardingHttpTest,AuthFilterPlatformTest,PlatformAuthInterceptorTest" "-Dsurefire.failIfNoSpecifiedTests=false"

.\mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test "-Dtest=PlatformAuditServiceTest,PlatformAuthControllerTest,AuditTenantLifecycleTest,TenantCatalogServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

期望：exit 0；0 failures/errors/skipped。`-Dsurefire.failIfNoSpecifiedTests=false` 只防止根 reactor 无同名类误报，不得掩盖真实失败。

### 6.4 静态语法 / 文档真值 / 覆盖率

```powershell
node --check shoppilot-gateway/src/main/resources/static/platform/app.js
python scripts/gen_status.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_coverage.py
python scripts/check_doc_links.py
python scripts/verify_onepager.py
```

期望：`node --check` exit 0；`gen_status.py --check`、`verify_doc_truth.py`、`check_coverage.py`、`check_doc_links.py`、`verify_onepager.py` 全部 exit 0。`gen_status.py` 只更新 `docs/STATUS.md` 的自动生成块，禁止手改数字。

### 6.5 既有平台 API 回归（可选，栈已起）

```powershell
pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1
```

期望：exit 0；既有 42 PASS / 0 FAIL / 0 SKIP 的读数不因本契约退化；证据按既有目录约定落 `eval/results/platform-onboarding-<stamp>/`。若本机无栈/凭证，记录 SKIP 原因，不冒充通过。

### 6.6 PowerShell 语法

只有改动 `.ps1` 时才跑：

```powershell
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
```

期望：exit 0。本契约默认不改 `.ps1`。

### 6.7 活体平台控制台冒烟（栈已起）

```powershell
$env:NODE_PATH = "<repo>\.tools\node_modules"
$env:SHOPPILOT_PLATFORM_BASE = "http://127.0.0.1:8082"
$env:SHOPPILOT_PLATFORM_USER = "<平台账号>"
$env:SHOPPILOT_PLATFORM_PASSWORD = "<平台口令>"
node scripts/verify-platform-console.mjs
```

期望：exit 0；输出 PASS/FAIL 明细；不打印令牌/口令/邀请码；缺 `NODE_PATH`/Playwright/凭证时 exit 2 并点名。该脚本不注册进 `scripts/run-frontend-smokes.mjs`，因为后者固定用租户演示口令跑 buyer/workspace/console 三条，不应被平台凭证绑架；如 D10-5 选择纳入 `run-acceptance.ps1`，在契约修订记录中追加。

### 6.8 卫生

```powershell
git diff --check
git status --short
```

期望：无空白错误；无 `target/`、`.tools/`、`.env`、日志、崩溃日志、历史证据目录改动。

---

## 7. Forbidden（实现轮硬禁面）

1. 不改 `AuthFilter`、`PlatformAuthInterceptor`、`WebMvcConfig`、`PlatformContext`、`JwtService`、`PlatformTenantController`、`TenantAdminClient`、`TenantCatalogClient`、`TenantCatalogService`、`TenantWriteService`、`Tenant`、`TenantAdminController`、`AccountActivation*`。
2. 不改 `pom.xml`/`package.json`/lockfile，不新增任何生产或开发依赖，不引入 Vue/React/组件库。
3. 不新增/修改任何 Flyway 迁移、schema、索引、种子。
4. 不改 `frontend-workspace/**`、`frontend-buyer/**`、`frontend-shared/**`、静态首页/调试台/工作台/买家端/widget。
5. 不改 `CONTEXT.md` 术语、既有 ADR 结论、`docs/adr/0093-*` 原文；D10-1 未选 B 时不得新建 ADR 0094。
6. 不改 gold、评测断言、阈值、指标分母、覆盖率地板、`judge()`；不为通过改任何既有测试断言。
7. 不写 `docs/contracts/**`、`knowledge/**`、`docker-compose.yml`、`config/channels.json`、`shoppilot-gateway/src/main/java/com/shoppilot/gateway/channel/**`。
8. 不移动/重命名/删除历史证据目录；不把本机日志、崩溃日志、`target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/` 纳入改动。
9. 不把令牌、口令、邀请码、内部 token 写进源码、日志、报告、fixture、证据或 URL；`DEEPSEEK_API_KEY` 等密钥只从 env/.env 读。
10. 不做 §1.4 列出的任何范围外功能，尤其：租户删除/改名、员工列表、重发邀请码、平台账号管理、租户账本查询、审计导出/图表、分页/时间范围。
11. 不在页面里用 `innerHTML` 拼接服务端字符串；不把令牌挂到 `window`/全局变量；不自动重试 401。
12. 不把 `/platform/` 改成需要服务端登录才能加载的页面；页面保持匿名入口，授权仍由 API 决定。

---

## 8. 风险与未达成（实现轮必须照登）

| 风险 | 处置/登记 |
| --- | --- |
| 静态内容测试只能证明源码关键字，不能证明浏览器行为 | 以 `scripts/verify-platform-console.mjs` 活体冒烟补足；若本机无栈，EVIDENCE 写 SKIP 与原因，不写 PASS |
| 平台页匿名，XSS 可从同源页面窃取内存令牌 | 所有服务端字符串用 `textContent`；静态测试 grep；不引入第三方脚本/CSP 变更（CSP 不在本契约） |
| 审计只取最近 ≤200 条，无分页 | 页面明确「最近 N 条」；不声称全量；后续票再评估分页 |
| H2 演示档重启清空平台账本 | 页面/证据写「当前账本」；不以重启前读数为持久化证据 |
| 租户不存在改状态返回 400 而非 404 | UI 只显示 message，不按状态码分支；登记为 B15 语义遗留，不在本契约修 |
| 重发邀请码、平台账号列表、租户账本 | 明确不在本契约；登记后续票 |
| 5 秒 operator 状态/pv 缓存导致停用后旧令牌最多 5 秒可用 | 沿用 ADR 0093；不在 UI 里伪造即时失效，不在本契约缩短 TTL |
| 5 秒目录缓存导致列表不是强实时 | 写后后端主动失效（`TenantAdminClient.java:49-68`）；UI 成功后重拉；跨实例 ≤5 秒仍只声明不证明 |

---

## 9. 实施顺序（一次只做一步，每步可验证）

1. **SP-5 后端过滤**：`PlatformAuditEventRowRepository.search` → `PlatformAuditService` 四参/三参委托 → biz-mock 控制器 `objectId` → 网关 `PlatformAuditClient` 四参/三参 → 网关控制器 `objectId`；补定向测试（AC5）。
2. **页面壳**：`index.html` + `platform.css` + `app.js` 的登录/退出/401/视图切换；补 `PlatformConsoleStaticTest`（AC2/AC3/AC11/AC12）。
3. **SP-6 租户列表与启停**：`GET /tenants`、状态动作、二次确认、错误态（AC7/AC10）。
4. **SP-6 建店与一次性邀请码**：表单、201 面板、失败分支、表单校验（AC8/AC9）。
5. **SP-5 审计视图**：数据库四条件查询、表格、空/错态、诚实性文案（AC4/AC6）。
6. **活体冒烟**：`scripts/verify-platform-console.mjs` 串起登录→建店→启停→审计过滤→401/502（AC14）。
7. **收尾**：`mvn verify`、`gen_status`、文档门禁、`docs/EVIDENCE.md`、`docs/CODE_MAP.md`、票 249 Handoff（AC13/AC15）。

> SP-6 放在 SP-5 视图前：审计页的组合过滤需要一个真实租户对象来验证，先让建店/启停产生 `PLATFORM_TENANT_*` 事件，再验收审计查询更省一次造数。

---

## 10. Owner 决策问题（5 个，每个 ≥2 候选 + 推荐 + 理由）

### D10-1 — 政策依据：本契约算「B15 AC10 缺口闭合」还是「新功能面」？

- **A. 新建 ADR 0094，记录 owner 政策覆盖（推荐）**：明确 SP-5/SP-6 是 B15 AC10/§3.8 已承诺产品面的补齐，同时承认 SP-5 被 B15 标为范围外，按 ADR 0033 先例由 owner 书面覆盖 v1.0.0 冻结线。只新增 ADR，不改既有结论。
- **B. 不新建 ADR，直接按 B15 AC10 缺口修复执行**：把两页都视为「已承诺未交付」的缺陷闭合；实现轮在票面引用 B15 AC10/§3.8。代价：SP-5 与 B15「审计大屏 UI 不在本轮」的原文存在解释张力。
- **C. 暂不实现，等 ADR 0030/0031 的外部触发**：登记为候选，不进 frontier。

推荐 **A**。理由：仓库对冻结期新功能要求书面政策依据；SP-5 的审计 UI 被 B15 明写排除，若伪装成纯缺口会留下审计争议。A 只多一份文档，不扩产品面。

### D10-2 — 审计查询深度：是否在本契约加 `objectId` 与 AND 组合？

- **A. action + operator + objectId AND 组合，不做时间范围/分页（推荐）**：改一个 `@Query` + 服务/控制器参数，能回答「某租户/某账号发生了什么」。
- **B. 只用现有 action/operator 二选一，不做后端改动**：SP-5 纯前端；代价是填两个条件时只能有一个生效，租户维度要靠肉眼翻列表。
- **C. 再加时间范围 + offset 分页**：查询能力更完整，但要新增参数、索引评估和更多测试，超出最小纵切。

推荐 **A**。理由：objectId 是审计第一现场；改动只碰查询，不碰表/写入/迁移，风险与收益匹配。若 owner 选 B，§3.4/AC5 与 §4.3 相应删除；若选 C，另开票扩契约。

### D10-3 — SP-6 是否包含「重发首管理员邀请码」？

- **A. 不包含；SP-6 只做租户生命周期（list/create/activate/disable）（推荐）**：保持最小纵切；重发登记后续票。
- **B. 包含**：需新增平台按租户列账号端点（复用 `TenantAdminClient.staff`）、UI 员工/账号列表、重发按钮，并解决「平台重发只写租户账本、不写平台账本」的审计缺口（`AccountActivationWriteService.java:66`）。范围明显变大。
- **C. 只对刚创建、仍在当前页面内存里的租户显示重发**：无需新端点，但刷新即丢失 `accountId`，是半条功能。

推荐 **A**。理由：「租户生命周期」的语义是租户状态，不是账号生命周期；B 会牵出平台账号列表与双账本缺口，应单独票。若 owner 要 B，先扩契约与 Allowed paths，再实现。

### D10-4 — 页面架构：无构建静态 ES module，还是新建 Vue 工程？

- **A. 无构建静态 ES module（`index.html` + `app.js` + `platform.css`）（推荐）**：不新增依赖/构建步骤；`node --check` + JVM 静态测试 + Playwright 冒烟可覆盖；与当前平台页同源。
- **B. 新建 `frontend-platform` Vue 工程，Vite 构建到 `static/platform/**`**：组件化、Vitest 更成熟；但新增工程、依赖、构建产物提交与 CI 字节检查，超出本契约最小范围。
- **C. 全部内联在 `index.html` 的单脚本**：文件最少；但无法 `node --check` 单独校验，静态测试与维护都更差。

推荐 **A**。理由：两个视图的复杂度不需要框架；仓库已有 `frontend-workspace/buyer` 两块 Vue 工程，再加第三块会让本轮从 UI 补齐变成工程迁移。

### D10-5 — 租户状态转换：只在前端约束，还是后端也加转换矩阵？

- **A. 只在前端约束，后端保持 B15 语义（推荐）**：UI 只暴露 DRAFT→ACTIVE、ACTIVE→DISABLED、DISABLED→ACTIVE；后端仍允许 `DRAFT→DISABLED` 等，不在本契约改 `TenantWriteService`。
- **B. 后端加转换矩阵**：拒绝 `DRAFT→DISABLED`、同状态重复写等；更安全，但要改冻结的租户状态服务、补测试，可能影响既有 B15 断言。
- **C. 前端约束 + 后端只加「同状态 no-op 不写审计」**：折中；仍需改 `TenantWriteService` 与双账本断言。

推荐 **A**。理由：本契约是 UI 补齐，不改租户状态机语义；后端仍可被 API 直接调用，真正的转换矩阵应另开票设计。前端约束足以防止页面误操作，AC10 可机器验证。

---

## 11. 修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-15 | v1 草案 | 只读勘察基线 `a4fb143`：实测 1091 tests / 190 suites；确认平台页只有登录框；定义 SP-5 审计查询页与 SP-6 租户生命周期 UI 的最小纵切；列出 12 条 AC、窄 Allowed paths、验证命令与 5 个 owner 决策问题；未实现、未提交、未 push | item 207 / 协调方 B17-SP 勘察任务；B15 契约 v1.0.5；ADR 0093 |
| 2026-12-15 | v1.0（冻结） | owner 裁决 D10-1=A、D10-2=A、D10-3=A、D10-4=A、D10-5=A（item 207 事件 e3333），全部取推荐：新建 ADR 0094 记录 owner 政策覆盖；审计查询加 objectId AND 组合；SP-6 不含重发邀请码；页面用无构建静态 ES module；状态转换只在前端约束。状态行改为已冻结，实现方开工 | owner 书面答复 item 207 |
| 2026-12-15 | v1.1（实现记录） | 按 v1.0 与 owner D10-1=A 实现 SP-5（action + operator + objectId AND 过滤，只读平台账本当前最近 ≤200 条，无时间范围/分页）与 SP-6（租户 list/create/activate/disable，不含重发邀请码，状态约束只在前端），新增 ADR 0094、票 249、静态控制台与冒烟脚本；本地全量 JVM **1103 tests / 191 suites**、定向测试、`node --check` 与文档五门禁通过；活体 `verify-platform-console.mjs` 因本机缺栈/凭证/Playwright 按 exit 2 记 SKIP（不冒充 PASS）；未改 §7 禁面与既有断言。**编辑性勘误留痕**：§4.1 与 §7 第 5 条写「仅当/未选 B 时新建 ADR 0094」，与 §10 D10-1 的 A=新建、B=不新建互反；实现按冻结状态行与 owner 裁决 D10-1=A 新建 ADR 0094，冻结正文未改，待协调方确认是否在后续文档修订中纠正措辞 | owner item 207 裁决；实现轮收尾（AC13/AC15） |

---

**草案结束。** 本文件不是冻结契约；冻结由协调方在 owner 对 §10 书面答复后执行。实现方不得以本草案开工。

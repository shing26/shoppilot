# B15-SP 契约草案：平台建店 → 首管理员 → 登录 → 建坐席

> **状态：草案 v0.1（2026-12-14），未冻结。** 本文件只做只读勘察与契约起草；未改产品代码、未加依赖、未起长驻服务、未跑写数据脚本、未开 PR。
> **基线：** 起草 worktree `HEAD = 0d9790c`（`origin/main`），分支 `b15-sp`；工作区仅有两处与本票无关的既有改动（`.mvn/wrapper/maven-wrapper.properties`、`mvnw.cmd`），本草案不提交它们。本文所有行号均在该 HEAD 上实测复核。
> **交付范围：** 15-A1，即 **SP-3（平台建店 → 店铺可见）+ SP-4（首管理员 → 登录 → 建坐席）合成一条链**。SP-CH（容器渠道连接保存 500）是**可选独立 S**，不是本链前置，不阻塞本契约（见 §1.2）。
> **裁决状态：** §2 的 D1–D4 **全部为「待裁决」占位**。§3 只是按推荐项写出的主路径，不表示 owner 已选定；裁决不同则按 §2 的联动表改 §3–§9。本文不假装任何一项已定。

---

## 0. 一句话

让平台运营者从「没有建店入口、没有平台身份、没有首管理员下发」的现状，走到一条可演示、可验证的链：**平台建店（默认未发布）→ 下发首管理员一次性激活码 → 首管理员激活并登录 → 店铺启用后首页/买家端无需重启即可见 → 首管理员建坐席、坐席登录进工作台**；同时把租户/店铺资料从三处写源收敛到一处，并明确 biz-mock 不可达时的 fail-closed 语义。本阶段只冻结契约，不实现。

---

## 1. 目标与范围

### 1.1 目标（15-A1 一条链）

一条端到端纵切，按顺序包含：

1. **SP-3 建店**：平台运营者创建租户（店铺），填写名称、行业域、配额与首管理员用户名；创建后默认 `DRAFT`（未发布），不出现在首页/买家端/公共目录。
2. **SP-4 首管理员**：创建租户的同一事务内创建首管理员账号，返回**一次性激活码**（只出现一次，库里只存哈希）；首管理员用激活码设置口令并登录，不依赖启动 seed、不依赖重启。
3. **店铺启用**：平台把租户从 `DRAFT` 置 `ACTIVE`；首页店铺卡片、公共店铺目录、店铺资料/行业域/配额在**无需重启**的情况下对同一网关实例立即可见（跨实例在 TTL 内可见，见 §3.3）。
4. **建坐席**：首管理员在工作台「员工」页看到员工列表，创建坐席（AGENT）并拿到一次性激活码；坐席激活、登录，拿到 AGENT 能力面（无员工/租户管理入口）。
5. **失败与边界**：重复租户号 409、非平台身份 403、弱口令 400、biz-mock 不可达 fail-closed、停用/未发布店铺不出现、审计含具名 actor。

### 1.2 范围内 / 范围外

**范围内（本契约只覆盖这些）：**

- 平台侧：平台运营身份的最小实现（D1 待裁决）、建店、启用/停用、首管理员激活码、员工列表与建坐席。
- 数据侧：租户/店铺资料/行业域/配额的单一写源与运行时传播（D2 待裁决）；H2 + PostgreSQL 双 Flyway 迁移。
- 产品面：首页店铺卡片动态化、调试台店铺列表去掉硬编码回退、工作台员工页与激活页、平台页（最小可用）。
- 审计：建店、启用/停用、账号创建/激活/重发激活码的具名 actor 留痕。
- 验证：JVM 测试、前端 typecheck/test/build、文档真值门禁、3 分钟演示脚本。

**范围外（明确不做，见 §7）：**

- **SP-CH（容器渠道连接保存 500）不在本契约。** 它是可选独立 S：`docker-compose.yml:333` 把 `./config` 只读挂载到 `/workspace/config:ro`，而 `ChannelConnectionStore.java:251` 用 `Files.writeString` 写 `channels.json`，`ChannelAdminController.save` 只捕获 `IllegalArgumentException`，`IOException` 直接 500；`docs/CHANNEL_CONNECTIONS.md:28` 又写「保存后重启容器即生效」，与只读挂载矛盾。SP-CH 不是 SP-3 的前置；若 owner 要本轮带做，必须另开票/扩契约，不能塞进 15-A1。
- 退款/审批/工单状态机、`WriteClaimGuard`、资金动作。
- 真实邮件/SMTP 下发激活码、找回口令、MFA、SSO、跨平台身份统一（ADR 0056/0086 的非目标原样保留）。
- 多店铺租户（1 租户 : N 店铺）、平台作为租户、平台级审计大屏。
- 租户删除/物理删除、租户改名/改号、员工删除。
- 多实例强一致证明（本机单实例 + TTL 语义；多实例只做「≤TTL 可见」的声明与测试边界）。

### 1.3 现状勘察结论（当前 HEAD 可机器复核）

#### 1.3.1 B14 对抗复核的四条 SP-3 caveat 逐条复核

| # | B14 caveat | 当前 HEAD 实测证据 | 结论 |
| --- | --- | --- | --- |
| 1 | **没有平台角色；店铺 ADMIN 可能跨租户写** | `UserRole` 只有 `BUYER/AGENT/ADMIN`，注释明写角色不是授权层级；`Capabilities.ADMIN_CAPABILITIES` 含 `TENANTS`；`OpsAuthorizationInterceptor` 把 `/api/v1/support/ops/tenants` 列为管理员专属面，`OpsController.tenants()`（`OpsController.java:299-308`）只做 `access.allowed() \|\| adminOnly()`；`RoleGuardAndActorTest` 固定了「店铺 ADMIN 可枚举全部租户 200 / 坐席 403 / ops token 200」。 | **仍成立。** 若把建店/改状态挂在 `/ops/tenants` 下，任何店铺 ADMIN 都能跨租户写。必须使用**新的平台专属前缀**与平台专属守卫，不能复用既有 GET 行为。 |
| 2 | **SP-3 单独做只是空壳** | `IdentityService.register`（`:106`）固定写 `UserRole.BUYER`（`:115`）；`createRoleAccount`（`:164`）存在但**没有 HTTP 暴露**；`IdentitySeedRunner`（`@Order(20)`，`:36`）只在启动时跑，且 `shoppilot.bizmock.identity.demo-password` 为空时直接跳过（`:48-52`）；它遍历所有租户，若 `buyer` 不存在就创建 buyer/agent/admin 三个共享演示口令账号（`:82-91`）。`AccountController` 的角色/状态端点要求**已存在的 ADMIN**（`requireAdmin` `:229`）；没有账号列表/建员工端点。 | **仍成立。** 只做「建租户行」不会产生可登录的首管理员；启动 seed 既不是即时下发，也会在含演示口令的环境里给平台新租户塞账号（§8 R5）。 |
| 3 | **三处写源、无传播契约** | ① biz-mock `tenants` 表（V1；`SeedRunner` T001–T003 + T004，`SeedRunner.java:63-66`、`:76-77`）只有 id/name/rate_limit_qps；② gateway `application.yml` 的 `tenant-domains`（`:178-184`）与 `store-profiles`（`:188-205`），以及启动时一次性加载的 `config/scenarios/*.json`（`ScenarioPackService` 构造期 `loadPacks`，优先级 pack > yml）；③ `static/index.html:432-435` 四张硬编码店铺卡、`static/console.html:371-372` 四行硬编码 fallback。另有 `RateLimitService.TENANT_QUOTA_TTL = 60s`（`:37`）与 `/api/admin/tenants` 拉取（`:155`）。`StoreProfileProperties.java:10-12` 的注释自己写着「名称与主营必须与 biz-mock 的 SeedRunner 保持一致，改一边就要改另一边」。 | **仍成立。** 三处都能独立定义「有哪些店、叫什么、什么行业、多少配额」；`StoreProfileService.find`（`:52-60`）与 `TenantDomainRegistry.resolve`（`:39-43`）在构造期/启动期读静态配置，新增租户不重启不可见。 |
| 4 | **`nav.ts` 有 tenants 能力但没有导航/视图；静态页有硬编码** | `frontend-workspace/src/lib/nav.ts:39` 的 `KNOWN_CAPABILITIES` 含 `tenants`，但 `NAV_ITEMS` 只有 7 个视图（queue/conversations/refunds/knowledge/quality/channels/operations）；`frontend-workspace/src/api.ts:28` 注释明写「`tenants` 目前没有工作台入口」。`static/index.html:432-435`、`static/console.html:371-372` 硬编码 T001–T004。 | **仍成立（措辞修正）：** 不是「完全没有消费」，而是**有能力常量、没有导航项与视图**；静态页仍把四家店写死。平台页与员工页必须新增。 |

#### 1.3.2 本票新发现的约束（不在 B14 四条里）

- **审计是租户域的，平台级建店没有现成账本。** `audit_event.tenant_id` 在 V5 里是 `not null`（`V5__audit_event.sql:15`）；`AuditService.publish` 用 `TenantContextHolder.tenantId()`（缺失即抛）；`AuditController` 按 `@TenantId` 过滤，跨店查不到。平台建店的审计只能记在**目标租户**下，或新增平台账本；本契约推荐前者并把它写成 AC9 的口径，平台级审计大屏不在本轮。
- **`AuthFilter` 不校验租户存在/状态。** `AuthFilter.shouldNotFilter`（`:43-62`）只放行静态/auth；`doFilterInternal` 验签后写 `TenantContext`，不查租户是否 `ACTIVE`。所以「停用店铺不出现」必须在目录/店铺资料/聊天准入各自收口，不能假设登录层已经挡住。
- **`JwtService` 的令牌必须有 `tid`。** 现有 `issue(...)` 全部带 tenant；`verify` 要求非空 `tid`；`TenantContext.Identity` 也要求 tenant。真做「无租户的平台令牌」会穿透认证核心（D1-B 的成本来源）。
- **V15 已占用，V16 空闲。** 两个迁移目录当前最新都是 `V15__knowledge_publish_state.sql`；`PostgresMigrationParityTest` 要求 H2/PG 版本集合一致。本票只能新增 V16，不能改 V15。
- **`docs/contracts` 在本仓不存在**（起草时 `ls docs/contracts` 失败）。任务书点名的「六文件」仍列为禁面；若后续出现，不得改。

### 1.4 约束与术语（不得自行改写）

- **租户 / 店铺 / 平台（ADR 0004 + `CONTEXT.md:59-65`）**：租户是数据隔离、缓存分区、限流配额与政策归属的**唯一单位**；「店铺」在电商域里是租户的业务叫法，酒店这类非零售租户不叫店；平台是运营方，**不是租户**。本契约不新增第二个隔离单位，不改写这三条定义。
- **账号（`CONTEXT.md:142-143`）**：用户名按 `(租户, 用户名)` 唯一；平台运营者不是租户账号，不能借用某个店铺的 ADMIN 身份来写别的租户（D1-C 因此不推荐）。
- **角色不是授权层级**：`BUYER/AGENT/ADMIN` 是角色，能力（capabilities）只是前端投影，不是 JWT claim；新增「员工」能力也不等于新增角色。
- **ops token 不是用户身份**（ADR 0058）：`X-Ops-Token` 是平台运维凭证；D1-A 复用它时，审计必须把操作人标成**自报**（`authenticated=false`），不能伪装成已认证账号。
- **口令红线（ADR 0029 / 0056 / 0086）**：仓库里没有默认口令；非 loopback 的默认凭证必须启动失败；身份域非目标包含找回口令与联邦身份；租户禁用不是口令重置。激活码是**一次性入驻凭证**，不是找回口令，也不是默认口令。
- **决策先例（ADR 0033 / 0092）**：v1.0.0 冻结后新功能必须有 owner 政策覆盖记录。实现轮先新增 `docs/adr/0093-platform-onboarding-and-tenant-catalog.md` 记录本轮范围与四项裁决；**不修改 ADR 0004/0056/0086 的结论原文**。若 D4 选择改变「租户=店铺」的口径，必须另立 ADR 覆盖 0004，本票停止并重新契约。
- **真值门禁**：`docs/STATUS.md` 由 `scripts/gen_status.py` 生成；README/STATUS 数字不得手改分母；`docs/EVIDENCE.md` 登记可复跑产物；历史证据目录不得移动/删除。

---

## 2. 待 owner 裁决的四个设计口径

> **状态：D1–D4 全部「待裁决」。** 每个候选都给出做法、代码影响面、取舍与推荐项；推荐项只表示起草方的工程判断，不表示 owner 已选定。§3 按推荐项写主路径；裁决不同时按 §2.5 联动修改。

### 2.0 汇总

| 编号 | 问题 | 推荐（待裁决） | 主要影响 |
| --- | --- | --- | --- |
| D1 | 平台运营身份用什么承载？ | **A：复用 `X-Ops-Token` + 必填 `X-Platform-Operator`，新增平台专属前缀；审计标自报** | 网关拦截器、平台控制器、平台页；不动 JWT/租户模型 |
| D2 | 三处写源如何收敛？biz-mock 不可达时哪些面 fail-closed？ | **A：biz-mock `tenants` 为唯一写源；网关短 TTL 目录客户端；静态页动态读取；写路径硬 fail-closed** | 双迁移、租户实体/服务、网关目录客户端、店铺资料/域名/配额/首页/调试台 |
| D3 | 首管理员怎么下发？员工列表怎么建坐席？ | **A：一次性激活码（哈希存储、TTL、单次使用）；租户 ADMIN 只能建 AGENT** | 用户表/身份服务、激活端点、员工页、seed 隔离 |
| D4 | 「租户=店铺」是否保持？ | **A：严格保持 ADR 0004 + CONTEXT；「店铺」只是电商域业务叫法；不新增 shop 实体** | 命名/文案；若选 B/C 需另立 ADR 并扩范围 |

### 2.1 D1 — 平台运营身份（待裁决）

**问题：** 现在没有平台角色，也没有平台账号。建店/启用/停用是跨租户写操作；如果复用店铺 ADMIN 或把写端点挂在既有 `/ops/tenants` 下，就会让任意店铺 ADMIN 获得跨租户写权限（§1.3.1 第 1 条）。需要决定：平台运营者是谁、凭什么凭证、审计记成谁。

**候选 A（推荐）：复用 `X-Ops-Token` + 必填 `X-Platform-Operator`，新增平台专属前缀**

- **做法：** 新增网关前缀 `/api/v1/support/ops/platform/**`，只认 `X-Ops-Token`；写请求必须带 `X-Platform-Operator: <name>`（缺失 400）。店铺 ADMIN/AGENT/BUYER 的 JWT 一律 403，即使角色是 ADMIN；ops token 缺失/错误按既有 `OpsAccess` 语义 401/403。平台控制器转发 biz-mock 时把 operator 名字放进 `X-Actor`，并显式 `X-Actor-Authenticated: false`（`ActorHeaders.of` 的缺省就是未认证）。既有 `GET /api/v1/support/ops/tenants` 的员工/ops 读行为**原样不动**。
- **代码影响面：** `OpsAuthorizationInterceptor` 增加 `PLATFORM_PREFIX` 分支（平台专属，先于管理员面判定）；新增 `web/PlatformTenantController`；新增 `tenant/TenantAdminClient`；新增 `static/platform/index.html`；`AuthFilter.shouldNotFilter`、`StaticEntryController`、`StaticEntryExemptionTest` 增加 `/platform/` 入口（只加断言，不改既有）；新增平台权限测试。**不动** `JwtService`、`AuthFilter` 的验签模型、`TenantContext`、`UserRole`。
- **优点：** 复用已有平台运维凭证与 `/api/admin/**` 平台作用域，改动最小；不引入「无 tid 令牌」；符合 ADR 0004（平台不是租户）与 ADR 0058（ops token 是平台凭证）；店铺 ADMIN 不再有跨租户写口。
- **缺点/风险：** ops token 是共享凭证，**操作人是自报的**（`authenticated=false`）；审计能记名字但不能证明「就是这个人」。若 owner 要求「平台操作人必须可认证、可吊销到个人」，A 不够，应选 B。令牌在浏览器里由平台页输入，需沿用调试台的「只放内存、不落库」做法。

**候选 B：平台运营者独立账号体系（`platform_operators` 表 + 平台登录 + 无租户令牌）**

- **做法：** 新增平台账号表与迁移；新增 `/auth/platform-login`；签发不含 `tid` 的平台令牌；`AuthFilter`/`JwtService`/`TenantContext` 支持「平台身份」分支；平台写审计 `authenticated=true`；平台页带登录表单。可复用现有 BCrypt、失败锁定、refresh 轮换。
- **代码影响面：** 新表 + V16/V17 迁移、`JwtService` 平台 claim、`AuthFilter` 平台路径、`TenantContext` 可空平台身份、平台登录/刷新、权限测试、前端平台登录页；还要定义平台账号的生命周期（创建/停用/改密/锁定），这部分 ADR 0056/0086 没有现成结论。
- **优点：** 具名且可认证的平台操作人；可按人吊销；审计强度最高。
- **缺点/风险：** 直接穿透认证核心，回归面最大；与「本轮只做 15-A1」相比明显扩范围；平台账号的创建者/初始凭证又是一个「首管理员」问题。**建议作为后续票，不在 15-A1 内做**；若 owner 坚持本轮要认证到个人，则必须扩契约、加迁移与 AC，并接受工期。

**候选 C：保留租户 `TPLAT`，用它的 ADMIN 当平台运营者**

- **做法：** seed 一个保留租户，平台操作者登录该租户的 ADMIN；写端点复用既有 `/ops/tenants` 的管理员面。
- **代码影响面：** 最小；主要是 seed + 文案 + 测试。
- **优点：** 代码最少，现有角色/令牌/审计都能用。
- **缺点/风险：** **与 ADR 0004「平台不作为租户」和 CONTEXT 直接冲突**；审计会记在 `TPLAT` 而不是目标租户；任何被授予 `TPLAT` ADMIN 的人都能跨租户写；「平台不是店铺」的产品口径被破坏。除非 owner 先另立 ADR 覆盖 0004，否则不可选。

**推荐（待裁决）：A。** 理由：15-A1 的关键风险是「跨租户写口」与「没有下发链路」，不是「平台操作人认证强度」；A 用最小改动封住跨租户写口，并把「自报操作人」如实写进审计。**若 owner 的验收口径是「平台操作人必须 authenticated=true」，则改选 B，并把平台账号生命周期纳入本票；C 需要先改 ADR 0004，不建议。**

**若裁决不同：** 选 B 时 §3.1/§3.7/§4 增加平台账号表、迁移、登录页与测试；§5 AC1/AC9 的 actor 认证位改为 `true`；§6 增加平台登录演示步骤；§8 增加平台账号生命周期风险。选 C 时本契约停止，先处理 ADR 0004 冲突。

### 2.2 D2 — 三处写源与 fail-closed（待裁决）

**问题：** 同一家店的存在性/名称/行业/资料/配额现在由三处独立定义（§1.3.1 第 3 条）。平台建店后，必须让首页、买家端、工作台、限流、店铺资料在**不重启**的情况下看到同一份事实；同时要定义 biz-mock 不可达时，哪些面拒绝服务、哪些面可以降级，不能出现「写了一半」或「静态回退假装成功」。

**候选 A（推荐）：biz-mock `tenants` 为唯一写源 + 网关短 TTL 目录客户端 + 静态页动态读取**

- **做法：**
  1. `tenants` 表扩展 `status`（`DRAFT/ACTIVE/DISABLED`）、`domain`（`ECOMMERCE/HOTEL`）、`business`、`guarantees`；`name`/`rate_limit_qps` 沿用。建店/改状态只写这张表，**不再写** gateway yml、scenario pack 或静态 HTML。
  2. biz-mock 新增内部目录端点 `GET /api/admin/tenants/catalog`（平台作用域，返回全部状态）；网关新增 `TenantCatalogClient`，默认 TTL **5 秒**，同一实例在平台写响应后主动失效本地缓存（下一次请求立即可见），其他实例 ≤5 秒。
  3. `StoreProfileService`、`TenantDomainRegistry`、`RateLimitService` 生产接线改为**目录优先**；`application.yml`/scenario pack 只作为**旧演示租户（T001–T004）的兼容回退**，DB 有该租户时 DB 胜出。保留既有构造器重载，既有单测不改断言。
  4. `static/index.html` 改为 `GET /api/v1/support/store-catalog`（匿名、只返回 `ACTIVE` 的 id/name/domain）；`static/console.html` 去掉 T001–T004 fallback，失败显示错误；首页失败显示明确错误态，**不显示四张假卡**。
  5. 公共目录端点加入 `AuthFilter.shouldNotFilter` 的精确放行；平台页 `/platform/` 同样加入静态入口三处（`AuthFilter`、`StaticEntryController`、`StaticEntryExemptionTest`）。
  6. **fail-closed 矩阵：** 写路径（建店/改状态/重发激活码）biz-mock 不可达 → 502 + 零副作用；公共目录/店铺资料 → 502（不回落静态）；新买家会话准入 → 503（不把未知状态当 ACTIVE）；`RateLimitService` 的默认 QPS 回退是**既有降载语义**，明确列为例外（它不是「这家店是否可被访问」的授权判断）。
- **代码影响面：** V16 双迁移、`Tenant` 实体、`SeedRunner` 回填 T001–T004、`TenantCatalogService`、`TenantAdminController`、网关 `TenantCatalogClient`、`StoreProfileService`/`TenantDomainRegistry`/`RateLimitService`/`StoreProfileController`/`ChatAdmission`、公共目录控制器、两个静态页、平台页、测试。若 owner 选「彻底删除静态副本」，还要删 yml 两块与 scenario pack 的 `stores/domain`（§4.12 条件路径），并接受相关既有测试按新行为改写（不得弱化断言）。
- **优点：** 一个写源，新建/停用立刻一致；无重启；店铺资料/域名/配额走同一条读路径；fail-closed 明确；符合 ADR 0004 的单一隔离单位。
- **缺点/风险：** biz-mock 成为店铺资料/域名的运行时依赖；TTL 内多实例可能短暂不一致；静态副本仍作为旧租户回退，需要启动一致性校验防止再次漂移；biz-mock 挂了会挡住新买家会话（可用性 vs 正确性的取舍，必须由 owner 明确接受）。

**候选 B：保留三处写源，biz-mock 写成功后发事件，网关/静态页订阅刷新**

- **做法：** 建店仍写 DB，同时发 Redis/事件；网关监听并更新内存 map；静态页仍从网关读；启动时做一次对账。
- **代码影响面：** 事件通道、订阅器、缓存失效、启动对账、三处写源的对账测试；仍要解决「yml/scenario/HTML 谁来写」。
- **优点：** 不改现有静态配置读取路径；对 biz-mock 读依赖较小。
- **缺点/风险：** 三处写源没有消失；事件丢失/顺序错就漂移；容器里 yml 只读、HTML 不会自己更新；仍需静态页动态化。**不推荐**，它把「同源」换成了「尽量同步」。

**候选 C：只写 yml/静态文件，网关重启生效**

- **做法：** 平台改 `application.yml`/`config/scenarios/*.json`，重启网关。
- **代码影响面：** 最小；但容器 `./config` 只读（`docker-compose.yml:333`），写不进去；重启违反「无需重启即时可见」。
- **优点：** 无新运行时依赖。
- **缺点/风险：** 直接违反本票 AC；容器只读；多实例要逐个重启；不可演示。**不推荐。**

**推荐（待裁决）：A。** 理由：它是唯一能同时满足「新增/停用即时可见」「三处写源收敛」「fail-closed 可判定」的方案。若 owner 不能接受 biz-mock 不可达时新买家会话 503，可把「读路径 fail-closed」降级为「目录 502 + 聊天沿用既有降级」，但必须明确写下例外，不能假装同源；写路径的硬 fail-closed 不变。

**若裁决不同：** 选 B 时 §3.3 改为事件同步、§4 增加事件通道与对账测试、§5 AC4/AC7 改为「≤事件延迟」；选 C 时本票无法满足 AC4/AC7，需重新定义验收或停止。

### 2.3 D3 — 首管理员下发与员工列表（待裁决）

**问题：** 建店后必须有一个能登录的 ADMIN。现有 `register` 只建 BUYER，`createRoleAccount` 没有 HTTP，`IdentitySeedRunner` 只在启动时跑且依赖共享演示口令。员工列表也不存在；`AccountController` 的角色/状态端点要求已存在的 ADMIN。需要决定首管理员的凭证怎么交给真人、员工怎么建。

**候选 A（推荐）：一次性激活码；首管理员与租户同事务创建；租户 ADMIN 只能建 AGENT**

- **做法：**
  1. 建店请求带 `adminUsername`/`adminDisplayName`；同一 DB 事务写 `tenants` 行 + 首 ADMIN 的 `users` 行（`pending_activation=true`、一个随机不可用口令哈希、`activation_token_hash`、`activation_expires_at`）+ 审计。响应只在这一次返回明文激活码（32 字节随机、Base64URL；库里只存 SHA-256；TTL 7 天；单次使用）。
  2. 新增 `POST /auth/activate`（`/auth/` 已被 `AuthFilter` 放行；网关转发 biz-mock `POST /api/identity/activate`，带 `X-Tenant-Id`）：校验租户+用户名+激活码，校验新口令（长度 ≥8，且不得等于用户名/租户号/命中静态弱口令拒绝表）→ 设口令、清 `pending_activation`、消费激活码、审计 `IDENTITY_ACCOUNT_ACTIVATED`。激活成功不自动签发会话，用户走普通登录。
  3. 员工列表：`GET /auth/accounts`（ADMIN）返回本租户 AGENT/ADMIN 的 id/username/role/status/pendingActivation/displayName；不返回口令哈希/激活码。`POST /auth/accounts`（ADMIN）创建 AGENT（**本轮不允许租户 ADMIN 建 ADMIN**，首管理员只能由平台建），返回一次性激活码；`POST /auth/accounts/{id}/activation`（ADMIN 或平台）重发激活码并作废旧码（防止码丢了没有出路）。
  4. `IdentitySeedRunner` 只对**演示租户**播种（如 T001–T003 的显式白名单/租户来源标记），平台新建租户永不获得共享演示账号；这样「建店后重启」不会冒出 demo admin。
  5. 前端：工作台新增「员工」视图（ADMIN 可见），列表 + 建坐席 + 激活码一次性展示；登录卡增加「激活账号」入口/页面。
- **代码影响面：** V16 给 `users` 加 `pending_activation`、`activation_token_hash`、`activation_expires_at`、`activation_issued_at`、`activation_used_at`；`UserAccount`/`IdentityService`/新 `AccountActivationService`/`IdentityController`；网关 `AccountController`/`IdentityClient`；`Capabilities` 加 `staff`（前端投影）；`frontend-workspace` 的 `ui.ts/nav.ts/api.ts/App.vue/SideNav.vue/LoginCard.vue` + 新员工/激活视图；`IdentitySeedRunner`；双迁移；测试。
- **优点：** 无默认/共享口令；运营者不掌握用户口令；冷启动可用（DB 持久化，不依赖 seed）；码可重发；审计能记「谁创建/谁激活」；符合 ADR 0029/0056/0086。
- **缺点/风险：** 激活码只显示一次，丢了必须重发；多一个激活页与状态位；`pending_activation` 是账号状态之外的派生位，前端/登录要一致处理；码的传递在演示里靠屏幕，生产投递不在本轮。

**候选 B：创建时返回随机初始口令 + 强制改密**

- **做法：** 账号直接 ACTIVE，返回随机初始口令；`users.must_change_password=true`；登录后强制改密。
- **代码影响面：** `users` 加 `must_change_password`；登录/刷新/改密流程加拦截；不需要激活码表/列；前端加改密强制页。
- **优点：** 实现比激活码少一个激活端点；首管理员立刻能登录。
- **缺点/风险：** 初始口令经运营者之手，等于运营者暂时知道用户口令；响应/日志泄露面更大；强制改密会改现有登录状态机；不如一次性码干净。**不推荐为默认。**

**候选 C：扩展 `IdentitySeedRunner`，启动时为每个租户建共享演示 ADMIN**

- **做法：** 建店后重启 biz-mock，seed 用 `SHOPPILOT_IDENTITY_DEMO_PASSWORD` 给新租户建 admin。
- **代码影响面：** 最小；只改 seed 遍历。
- **优点：** 代码最少。
- **缺点/风险：** 违反「无默认口令」红线（ADR 0029/0056）；依赖重启，违反即时可见；共享口令不可追责；还会给平台新租户塞 buyer/agent。**不推荐。**

**推荐（待裁决）：A。** 理由：它是唯一同时满足「无默认口令」「不依赖重启」「可审计」「可重发」的方案。需要 owner 一并确认三个子口径：(a) 激活码 TTL 7 天是否可接受；(b) 租户 ADMIN 只能建 AGENT（首管理员只能平台建）是否够用；(c) 激活审计的 actor 记账号名、`authenticated=false`（凭码持有）是否可接受，还是要求激活后补一条登录审计。

**若裁决不同：** 选 B 时 §3.4/§4/§5 改为初始口令 + 强制改密，AC3 的「码哈希/单次使用/重发」改为「初始口令只回一次 + 首登强制改密」；选 C 时本票与 ADR 0029/0056 冲突，停止。

### 2.4 D4 — 「租户=店铺」口径（待裁决）

**问题：** 平台动作叫「建店」，但 CONTEXT 明确「店铺」只是电商域里租户的业务叫法，酒店这类非零售租户不叫店；ADR 0004 规定租户是唯一隔离单位、平台不是租户。需要 owner 确认：15-A1 是否严格保持这个口径，还是趁机引入「租户下的店铺」实体。

**候选 A（推荐）：严格保持 ADR 0004 + CONTEXT，不新增 shop 实体**

- **做法：** 一个租户 = 一个业务主体（电商域里就是一家店；酒店域里是一个酒店租户）；`domain` 区分 `ECOMMERCE/HOTEL`；平台页按域显示「店铺（租户）」或「租户（酒店）」，不把「店铺」升格成与租户并列的隔离单位；首管理员/员工/配额/审计都按租户走。D2-A 的 `business/guarantees` 直接放 `tenants` 行。
- **代码影响面：** 只有 D2 的列与文案；无新实体/新隔离维度。
- **优点：** 与现有术语、缓存 key、限流、审计、订单归属校验完全一致；15-A1 不引入第二套权限模型。
- **缺点/风险：** 连锁品牌「一个租户多家店」不能表达；若未来要 1:N，需要新 ADR 与迁移。**本轮明确不做。**

**候选 B：租户与店铺 1:1，但店铺资料拆到独立 `shop_profile` 表**

- **做法：** `tenants` 保持最小（id/name/status/quota），`shop_profile(tenant_id unique, domain, business, guarantees)` 单独存；目录查询 join。
- **代码影响面：** 多一张表 + V16 迁移；`TenantCatalogService` join；D2-A 的列位置改变；测试多一层。
- **优点：** 租户表更薄；未来店铺资料扩展有地方放；仍保持 1:1。
- **缺点/风险：** 15-A1 多一张表/一次 join，收益只是形式上的分层；与「三处写源收敛」无直接关系。**可作为 D4 的次选，但不推荐本轮做。**

**候选 C：租户 1:N 店铺（连锁/多门店）**

- **做法：** 新增 `shops` 表，租户下有多个店铺；订单/会话/政策/审计要增加 `shopId` 维度；平台可在一个租户下建多家店。
- **代码影响面：** 订单归属双条件要变成三条件，缓存 key/限流/检索/审计/权限全部要重定义；需要新 ADR 覆盖 0004；15-A1 无法在现有范围内完成。
- **优点：** 支持连锁品牌。
- **缺点/风险：** 直接违反 ADR 0004 与 CONTEXT 的「唯一单位」；跨店串号/越权风险大幅上升。**本轮明确不做；若 owner 要，先另立 ADR，本票停止。**

**推荐（待裁决）：A。** 理由：15-A1 的产品动作是「平台建一个可对话的业务主体」，不是「多门店管理」；A 与现有隔离/审计/限流/订单校验同构，风险最低。若 owner 认为「店铺」必须成为独立实体，选 B 并把 D2-A 的资料列改到 `shop_profile`；选 C 则本票范围不成立。

### 2.5 裁决联动表

| 裁决 | §3 变化 | §4 变化 | §5 变化 | §8 变化 |
| --- | --- | --- | --- | --- |
| D1-A | 按 §3.1 写平台前缀/actor | 平台控制器/客户端/页面 | AC1/AC9 按 `authenticated=false` | 自报 actor、令牌暴露面 |
| D1-B | 增加平台登录/平台令牌分支 | 新表/迁移/JWT/AuthFilter/TenantContext/登录页 | AC1/AC9 改 `authenticated=true`；增加平台账号生命周期 AC | 认证核心回归、平台账号创建者问题 |
| D1-C | 本契约停止 | — | — | ADR 0004 冲突 |
| D2-A | 按 §3.3 写单一写源/TTL/fail-closed | 目录客户端、迁移、静态页、平台页 | AC4/AC5/AC7/AC8 | TTL/多实例/可用性取舍 |
| D2-B | 改事件同步 | 事件通道/对账 | AC4/AC7 改事件延迟 | 漂移/事件丢失 |
| D2-C | 无法满足 AC4 | 仅 yml/静态 | 需改验收或停止 | 只读挂载/重启 |
| D3-A | 按 §3.4 写激活码/员工 | 激活列/服务/端点/员工页 | AC3/AC6 | 码丢失/重发/投递 |
| D3-B | 改初始口令+强制改密 | `must_change_password`/登录流程 | AC3 改写 | 初始口令泄露面 |
| D3-C | 与 ADR 0029/0056 冲突 | seed | — | 默认口令红线 |
| D4-A | 按 §3.3 写 tenants 列/文案 | 无新实体 | AC8/AC10 文案 | 未来 1:N 需新 ADR |
| D4-B | 资料列改 `shop_profile` | 多一张表/迁移 | AC8 加 join 断言 | 多一层一致性 |
| D4-C | 本契约停止 | — | — | ADR 0004 冲突 |

---

## 3. 方案主路径（按推荐项；【】标注随裁决变化）

> 以下按 **D1-A / D2-A / D3-A / D4-A** 写主路径。任何一个裁决改变，按 §2.5 联动修改；不把推荐项当已定事实。

### 3.1 身份与权限（D1-A）

**平台专属前缀：** `/api/v1/support/ops/platform/**`。

**准入规则（顺序固定）：**

1. `X-Ops-Token` 缺失 → 401；错误 → 403（沿用既有 `OpsAccess`/`OpsAuthorizationInterceptor` 语义）。
2. ops token 有效但写请求缺 `X-Platform-Operator` → 400 `platform.operator.required`，不落任何写。
3. 店铺 ADMIN/AGENT/BUYER 的 JWT（即使 `role=ADMIN`）→ 403 `role.denied`；平台前缀**不接受**租户账号。
4. 既有 `GET /api/v1/support/ops/tenants` 的「店铺 ADMIN/ops token 可读、坐席 403」行为**保持不变**，既有测试不改断言；平台写口是新前缀，不挂在旧端点下。

**平台端点（推荐项）：**

| 方法 | 路径 | 用途 | 成功 | 主要失败 |
| --- | --- | --- | --- | --- |
| GET | `/api/v1/support/ops/platform/tenants` | 列全部租户（含 DRAFT/DISABLED） | 200 | 401/403 |
| POST | `/api/v1/support/ops/platform/tenants` | 建店 + 首管理员 + 激活码 | 201 | 400/403/409/502 |
| POST | `/api/v1/support/ops/platform/tenants/{tenantId}/status` | `ACTIVE`/`DISABLED` | 200 | 400/403/404/409/502 |
| POST | `/api/v1/support/ops/platform/tenants/{tenantId}/accounts/{accountId}/activation` | 重发首管理员激活码（可选，建议保留） | 200 | 403/404/410/502 |

**平台页：** `/platform/`（匿名静态入口，页面内输入 ops token 与 operator 名字；token 只放内存，不写 localStorage/不落库；沿用 `console.html` 的调试台做法）。入口三处必须同时改：`AuthFilter.shouldNotFilter`、`StaticEntryController` 的 `/platform`/`/platform/` 转发、`StaticEntryExemptionTest` 的新增断言（只加不改）。

**审计 actor：** 平台写请求把 `X-Platform-Operator` 传给 biz-mock 的 `X-Actor`，`X-Actor-Authenticated: false`；租户 ADMIN 的写请求由网关从已验签 JWT 取 username，`X-Actor-Authenticated: true`。**不得**把 ops token 写进审计/日志。

### 3.2 建店（D2-A / D3-A / D4-A）

**请求（平台）：**

```json
{
  "tenantId": "T005",
  "name": "示例店铺名",
  "domain": "ECOMMERCE",
  "rateLimitQps": 200,
  "adminUsername": "admin",
  "adminDisplayName": "首管理员"
}
```

**校验：**

- `tenantId`：`^T[0-9]{3,6}$`，不得与既有租户重复；重复 → 409 `tenant.exists`。
- `name`：1–64 字符，非空白。
- `domain`：`ECOMMERCE|HOTEL`；不传默认 `ECOMMERCE`（或按 owner 口径必填）。
- `rateLimitQps`：1–10000。
- `adminUsername`：沿用 `IdentityService.validateUsername` 的规则；`(tenant, username)` 唯一。
- `adminDisplayName`：可空，空则用 username。

**事务步骤（biz-mock 本地事务）：**

1. 插入 `tenants` 行：`status=DRAFT`、`domain`、`business`/`guarantees`（可空）、`rate_limit_qps`。
2. 插入首 ADMIN `users` 行：`role=ADMIN`、`pending_activation=true`、随机不可用口令哈希（不返回）、`activation_token_hash`、`activation_expires_at=now+7d`、`activation_issued_at=now`。
3. 写审计 `TENANT_CREATED`（`objectType=TENANT`、`objectId=tenantId`、actor=operator、`authenticated=false`、detail 含 `domain/status= DRAFT/adminUsername`，**不含激活码**）。
4. 写审计 `IDENTITY_ACCOUNT_CREATED`（`objectType=USER`、`objectId=accountId`、detail 含 `role=ADMIN/method=activation_code`）。
5. 事务提交后，响应返回租户视图 + `activation: {username, code, expiresAt}`；**明文 code 只在这里出现一次**。

任一步失败 → 整体回滚，返回 5xx/502 统一错误信封；不得留下租户行、账号行或激活码。**不写** gateway yml/scenario/static 文件。

**数据模型（V16，D2-A + D3-A）：**

| 表 | 新增列 | 说明 |
| --- | --- | --- |
| `tenants` | `status varchar(16) not null default 'ACTIVE'` | 既有 T001–T004 回填 `ACTIVE`；新租户显式 `DRAFT` |
| `tenants` | `domain varchar(16) not null default 'ECOMMERCE'` | T004 回填 `HOTEL`；新租户按请求 |
| `tenants` | `business varchar(255)` | 店铺主营；可空 |
| `tenants` | `guarantees varchar(512)` | 店铺承诺摘要；**不进 Prompt**（沿用 `StoreProfileService` 口径） |
| `tenants` | `updated_at timestamp(6) with time zone` | 目录排序/排障；可空 |
| `users` | `pending_activation boolean not null default false` | 首管理员/新坐席为 true；既有账号回填 false |
| `users` | `activation_token_hash varchar(64)` | SHA-256 hex；明文不落库 |
| `users` | `activation_expires_at timestamp(6) with time zone` | TTL |
| `users` | `activation_issued_at timestamp(6) with time zone` | 重发/排障 |
| `users` | `activation_used_at timestamp(6) with time zone` | 单次使用 |

> 若 D4-B：`business/guarantees/domain` 移入 `shop_profile(tenant_id unique, ...)`，V16 相应改为建表；`tenants` 只留 status。

### 3.3 店铺资料 / 行业域 / 首页目录同源与运行时传播（D2-A）

**权威链：**

```
平台/租户 ADMIN 写 → biz-mock tenants（唯一写源）
                     ↓ GET /api/admin/tenants/catalog（内部 token）
              gateway TenantCatalogClient（TTL 5s，写后本实例主动失效）
                     ↓
   StoreProfileService / TenantDomainRegistry / RateLimitService / 公共目录 / 首页
```

**读取优先级：**

1. `TenantCatalogClient` 命中（DB 有该租户）：DB 的 status/name/domain/business/guarantees/quota。
2. DB 没有该租户，但 `application.yml`/scenario pack 有（T001–T004 旧演示租户）：兼容回退，保持既有测试与演示可用；启动时校验 DB 与静态副本一致性（不一致告警/测试失败，**不静默取静态**）。
3. 都没有：`StoreProfileService` 不追加、`TenantDomainRegistry` 返回 `UNKNOWN`、店铺资料 404。

**公共目录：** `GET /api/v1/support/store-catalog`（匿名，精确加入 `AuthFilter.shouldNotFilter`）只返回 `ACTIVE` 的 `{tenantId, name, domain}`；不返回配额、guarantees、账号等内部字段。首页用它渲染卡片；空/失败显示明确错误态，**不显示硬编码的四张卡**。`console.html` 仍用 `/api/v1/support/ops/tenants`（员工/ops token），但删除 T001–T004 fallback。

**店铺资料：** `GET /api/v1/support/store-profile` 仍从已验签上下文取租户；`ACTIVE` 返回资料，`DRAFT/DISABLED` 返回 404（不泄露存在性），目录不可达返回 502。

**聊天准入：** `ChatAdmission.check` 在限流前查目录状态：`ACTIVE` 放行；`DRAFT/DISABLED` → 拒绝（403/503，具体码在实现轮统一）；目录不可达 → 503 `tenant.catalog.unavailable`，不创建会话/工单。保留既有 4 参构造器作为测试兼容重载，生产用带目录客户端的 5 参构造器。

**fail-closed 矩阵（推荐口径）：**

| 面 | biz-mock 可达 | biz-mock 不可达 |
| --- | --- | --- |
| 建店 / 改状态 / 重发激活码 | 按事务 | **502，零副作用**；不写本地文件/缓存 |
| 公共目录 | 200（仅 ACTIVE） | **502**；首页错误态，无静态回退 |
| 店铺资料 | 200（ACTIVE）/404 | **502** |
| 新买家会话准入 | ACTIVE 放行；非 ACTIVE 拒绝 | **503**；不建会话/工单 |
| 租户限流配额 | 目录值 | 既有默认 QPS 回退（**明确例外**：降载语义，不是访问授权） |
| 平台页列表 | 200 | 502 + 错误文案 |

> 若 owner 不接受「biz-mock 挂了新买家会话 503」，只能把该行改为「沿用既有降级」，并在 AC7 明确记录例外；不得把静态配置当 ACTIVE 证据。

### 3.4 首管理员与员工列表（D3-A）

**状态机（账号侧，不新增 `UserRole`）：**

```
[建店事务] 首 ADMIN: pending_activation=true, activation_token_hash=H(code)
   │  POST /auth/activate（tenantId+username+code+newPassword）
   ├─ 码错/过期/已用 → 400/410/409；账号仍 pending
   ├─ 弱口令 → 400；账号仍 pending，码不消费
   └─ 成功 → password_hash=新口令, pending_activation=false,
             activation_used_at=now, token_hash=null
                │
                └─ POST /auth/login → JWT（tid/role=ADMIN/accountId/username）→ 工作台
```

**员工（租户 ADMIN）：**

| 方法 | 路径 | 权限 | 说明 |
| --- | --- | --- | --- |
| GET | `/auth/accounts` | 租户 ADMIN | 本租户 AGENT/ADMIN 列表；不含买家；不含哈希/激活码 |
| POST | `/auth/accounts` | 租户 ADMIN | 只建 `AGENT`；返回一次性激活码；审计具名 actor |
| POST | `/auth/accounts/{id}/activation` | 租户 ADMIN 或平台 | 重发激活码，旧码立即失效；审计 |
| POST | `/auth/accounts/{id}/status` | 既有行为 | 不改既有口径 |
| POST | `/auth/accounts/{id}/role` | 既有行为 | 不改既有口径；本轮员工创建不经过它 |

**弱口令（400）：** 长度 <8；等于 username 或 tenantId（忽略大小写）；命中仓库内静态弱口令拒绝表。**契约不写任何示例口令**；拒绝表本身只放明显的占位词，不引入新依赖。

**激活码：** 32 字节 `SecureRandom` → Base64URL；DB 只存 SHA-256；TTL 7 天；单次使用；重发生成新码并覆盖旧 hash。激活端点只做「码 + 新口令」校验，不返回 JWT；不把码写日志/审计/响应头。

**seed 隔离：** `IdentitySeedRunner` 只对演示租户白名单（T001–T003）播种；T004 及平台新建租户不获得 buyer/agent/admin 演示账号。这样「平台建店后重启」不会冒出共享口令账号（§8 R5）。

**前端：** 工作台 `Capabilities` 增加 `staff`（仅 ADMIN）；`WorkspaceView` 增加 `staff`；侧栏 ADMIN 可见「员工」；员工页列出账号、建坐席、一次性展示激活码；登录卡增加「激活账号」入口，激活页只收 tenantId/username/code/newPassword。

### 3.5 配额（D2-A）

- `RateLimitService` 的租户配额改为从 `TenantCatalogClient` 读取，TTL 5s；平台建店响应后本实例主动失效，下一次请求用新配额。
- 保留既有「目录不可达 → 默认 QPS」的回退；这是降载可用性，不是租户状态授权，写入 §3.3 的例外。
- 既有 `TENANT_QUOTA_TTL=60s` 不再作为生产路径；保留旧构造器/字段仅为测试兼容，新测试断言 5s 与写后失效。

### 3.6 租户状态对产品面的影响（建议口径，随 D2/D4 裁决）

| 状态 | 公共目录/首页 | 店铺资料 | 买家聊天准入 | 员工/管理员登录 | 平台可见 |
| --- | --- | --- | --- | --- | --- |
| `DRAFT`（未发布） | 不出现 | 404 | 拒绝 | **允许**（首管理员要先配置） | 可见/可启用 |
| `ACTIVE` | 出现 | 200 | 放行 | 允许 | 可见/可停用 |
| `DISABLED`（停用） | 不出现（≤TTL） | 404 | 拒绝 | **允许**（用于修复/导出；是否只读留 owner 定） | 可见/可再启用 |

- **不做物理删除**；停用是终态可逆（`DISABLED → ACTIVE`）。
- 买家登录层**不强制**拦截（本轮范围外）；买家业务入口在 `ChatAdmission`/店铺资料/目录收口。若 owner 要求「停用店铺的买家连登录都不行」，追加 `AccountController` 的租户状态检查与 AC5 新断言（会增加改动面）。
- 所有状态变更写审计 `TENANT_ACTIVATED` / `TENANT_DISABLED`；`DRAFT → ACTIVE` 才能被公共目录看到。

### 3.7 审计（D1-A / D3-A）

| 动作常量 | 触发 | actor | authenticated | objectId | detail（不含敏感值） |
| --- | --- | --- | --- | --- | --- |
| `TENANT_CREATED` | 建店事务 | `X-Platform-Operator` | false | tenantId | `domain`, `status=DRAFT`, `adminUsername` |
| `TENANT_ACTIVATED` | DRAFT/DISABLED → ACTIVE | operator | false | tenantId | `from`, `to` |
| `TENANT_DISABLED` | ACTIVE → DISABLED | operator | false | tenantId | `from`, `to` |
| `IDENTITY_ACCOUNT_CREATED` | 首管理员/坐席创建 | operator 或租户 ADMIN | false/true | accountId | `role`, `method=activation_code` |
| `IDENTITY_ACCOUNT_ACTIVATED` | 激活成功 | 账号 username | false（凭码；建议） | accountId | `method=activation_code` |
| `IDENTITY_ACCOUNT_ACTIVATION_REISSUED` | 重发码 | operator 或租户 ADMIN | false/true | accountId | `expiresAt`（不含码） |

- 平台建店的审计落在**目标租户**下：`AuditService` 增加显式租户重载（`publishForTenant(tenantId, ...)`），避免在平台作用域里 `TenantContextHolder.tenantId()` 抛错；既有 `publish` 行为不变。
- 审计查询仍走 `/api/audit` + `X-Tenant-Id`（租户域）；平台跨租户审计大屏不在本轮。演示脚本可用内部 token + 目标租户头读回。
- **禁止**把激活码、口令、口令哈希、ops token 写进 `detail`、日志、响应头。

### 3.8 前端入口（D2-A / D3-A）

- **平台页 `/platform/`**：匿名静态页；输入 ops token + operator 名字；建店表单、租户列表（状态）、启用/停用、激活码一次性展示（复制 + 「只显示一次」警告）。不引入新前端依赖。
- **首页 `/`**：店铺卡片改为 `fetch('/api/v1/support/store-catalog')`；加载/空/错误三态；错误时不显示硬编码卡。
- **调试台 `/console.html`**：保留员工/ops 读店铺列表，但删除 T001–T004 fallback；失败显示错误。
- **工作台 `/workspace/`**：ADMIN 增加「员工」导航与视图；登录卡增加「激活账号」；AGENT 看不到员工/租户入口；新增 `staff` capability 只在前端投影，不进 JWT。
- **构建产物：** `frontend-workspace` 重新 build，`static/workspace/**` 提交；CI 的字节级检查必须过。

---

## 4. Allowed paths（精确到文件；实现轮只允许这些）

> 路径以仓库根为基准；`**` 只用于构建生成目录。未列出的主代码/测试/配置一律不许改。实现轮若确需新增测试文件，先在本契约追加路径，不得先斩后奏。

### 4.1 契约 / tracker / ADR / 文档

- `plans/b15-sp-platform-onboarding.md`（本文件；实现轮按 §12 修订记录追加）
- `.scratch/shoppilot-mvp/issues/248-b15-sp-platform-onboarding.md`（新建票）
- `.scratch/shoppilot-mvp/README.md`（frontier 状态）
- `docs/adr/0093-platform-onboarding-and-tenant-catalog.md`（新建；记录 owner 政策覆盖与 D1–D4 裁决）
- `docs/EVIDENCE.md`（登记本轮证据与复跑命令）
- `docs/CODE_MAP.md`（新增平台/租户目录/员工页落点）
- `docs/STATUS.md`（由脚本生成，不手改数字）
- `README.md`（仅数字/状态同步）
- `CONTEXT.md`（**只允许新增**「平台运营者」「店铺目录」「激活码」「员工」等词条；不得改写既有定义）
- `RUNBOOK.md`（平台入口、ops token/operator 头、环境变量说明）
- `docs/PROJECT_PLAN.md`（仅当前方向/本轮状态同步）

### 4.2 共享契约（shoppilot-tool-api）

- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantCreateRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantStatusRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantCatalogEntry.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/AccountActivationRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/StaffAccountCreateRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/StaffAccountView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/ActivationTicket.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java`（只加常量，不改既有值）

> **不改** `UserRole.java`：平台运营者不是第四个角色；员工/坐席仍是 `AGENT`，首管理员仍是 `ADMIN`。

### 4.3 biz-mock 主代码

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/Tenant.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/UserAccount.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/TenantRepository.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/UserAccountRepository.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/seed/SeedRunner.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/seed/IdentitySeedRunner.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/TenantCatalogService.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/AccountActivationService.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/IdentityService.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/audit/AuditService.java`（只加显式租户重载）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/TenantAdminController.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/IdentityController.java`

> `AdminController.java` 不在清单：既有 `GET /api/admin/tenants` 保持原样，新目录端点放在 `TenantAdminController`；`InternalAuthFilter` 不改（`/api/admin/**` 已是平台作用域）。

### 4.4 biz-mock 双 Flyway 迁移

- `shoppilot-biz-mock/src/main/resources/db/migration/V16__tenant_catalog_and_activation.sql`（新）
- `shoppilot-biz-mock/src/main/resources/db/migration-postgresql/V16__tenant_catalog_and_activation.sql`（新）

> V15 已被 `knowledge_publish_state` 占用；只允许 V16。两目录版本集合必须一致，`PostgresMigrationParityTest` 必须过。

### 4.5 biz-mock 测试

- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/TenantCatalogServiceTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/TenantAdminControllerTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/AccountActivationServiceTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/IdentityAccountAdminTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/IdentitySeedIsolationTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformOnboardingIntegrationTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/SchemaMigrationTest.java`（**只加断言**：新列存在、既有断言不动）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/AuditTenantLifecycleTest.java`（新）

### 4.6 gateway 主代码

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/TenantCatalogClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/TenantAdminClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformTenantController.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StoreCatalogController.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsAuthorizationInterceptor.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StaticEntryController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StoreProfileController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatAdmission.java`（保留 4 参兼容构造器，生产用 5 参）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AuthFilter.java`（只加精确放行）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/Capabilities.java`（加 `STAFF`）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AccountController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/IdentityClient.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/store/StoreProfileService.java`（保留既有构造器兼容重载）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/config/TenantDomainRegistry.java`（保留既有构造器兼容重载）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ratelimit/RateLimitService.java`

> `JwtService.java`、`TenantContext.java`、`UserRole.java`、`OpsController.java` 不在清单：D1-A 不改 JWT/租户模型，既有 GET 行为不动。

### 4.7 gateway 测试

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformTenantControllerTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsPlatformAuthorizationTest.java`（新；不改既有 `OpsAuthorizationInterceptorTest`/`RoleGuardAndActorTest`）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/StoreCatalogControllerTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/AccountControllerActivationTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/AccountControllerStaffTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/ChatAdmissionTenantStatusTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformOnboardingHttpTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/tenant/TenantCatalogClientTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/store/StoreProfileServiceCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/config/TenantDomainRegistryCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ratelimit/RateLimitServiceCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/StaticEntryExemptionTest.java`（**只加** `/platform/`、`/platform/index.html`、公共目录路径断言；既有断言不动）

### 4.8 gateway 配置 / 静态资源 / 生成产物

- `shoppilot-gateway/src/main/resources/application.yml`（只加 `shoppilot.tenant-catalog.ttl-seconds: 5` 与注释；既有 `tenant-domains`/`store-profiles` 保留为 T001–T004 兼容回退）
- `shoppilot-gateway/src/main/resources/static/index.html`
- `shoppilot-gateway/src/main/resources/static/console.html`
- `shoppilot-gateway/src/main/resources/static/platform/index.html`（新）
- `shoppilot-gateway/src/main/resources/static/workspace/**`（前端 build 生成；提交）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅当 buyer 端错误文案需要改；否则不动）

### 4.9 frontend-workspace

- `frontend-workspace/src/lib/ui.ts`
- `frontend-workspace/src/lib/nav.ts`
- `frontend-workspace/src/lib/nav.test.ts`（只加断言）
- `frontend-workspace/src/api.ts`
- `frontend-workspace/src/App.vue`
- `frontend-workspace/src/App.test.ts`（只加断言）
- `frontend-workspace/src/components/SideNav.vue`
- `frontend-workspace/src/components/LoginCard.vue`
- `frontend-workspace/src/components/LoginCard.test.ts`（只加断言）
- `frontend-workspace/src/components/StaffView.vue`（新）
- `frontend-workspace/src/components/StaffView.test.ts`（新）
- `frontend-workspace/src/components/ActivateAccountView.vue`（新）
- `frontend-workspace/src/components/ActivateAccountView.test.ts`（新）
- `frontend-workspace/src/types.ts`（仅类型补充）

### 4.10 scripts

- `scripts/verify-platform-onboarding.ps1`（新；3 分钟演示 + 失败路径 + JSON/MD 证据）
- `scripts/check-ps-syntax.ps1`（不改；只跑）

### 4.11 条件允许（仅当对应裁决选中时）

- **D2 选「彻底删除静态副本」：** `shoppilot-gateway/src/main/resources/application.yml`（删 `tenant-domains`/`store-profiles` 两块）、`config/scenarios/ecommerce.json`、`config/scenarios/hotel.json`（删 `stores`/`domain`，保留 `promptAddendum`）、`docs/SCENARIO_PACKS.md`；相关既有测试（`StoreProfileServiceTest`/`TenantDomainRegistryTest`）**只允许按新行为改夹具，不得弱化断言**，且需 owner 书面同意。
- **D1 选 B：** 新 `platform_operators` 表与 V17（或 V16 内建表，取决于实现顺序）、`JwtService.java`、`AuthFilter.java`、`TenantContext.java`、平台登录页、平台账号生命周期测试；本契约的 AC1/AC9/§6 相应扩展。
- **D3 选 B：** `users.must_change_password`、`AccountController.java` 登录/改密流程、强制改密页、相关测试。
- **D4 选 B：** `shop_profile` 表与 V16/V17、`TenantCatalogService` join、测试；D4 选 C 则本契约停止。

### 4.12 明确不允许（即使看起来相关）

- `docs/contracts/**`（当前不存在；任务书点名的六个契约文件若出现也不得改）
- `knowledge/**`（文件语料）
- `.gitattributes`
- `docs/adr/0004-*`、`0029-*`、`0056-*`、`0086-*`（结论原文一字不动；只允许新增 0093）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsAuthorizationInterceptorTest.java`、`RoleGuardAndActorTest.java`（既有断言不动；新测试另起文件）
- 退款状态机、`WriteClaimGuard`、gold、阈值、指标分母、`judge()`、覆盖率地板
- `docker-compose.yml`、`config/channels.json`、`shoppilot-gateway/src/main/java/com/shoppilot/gateway/channel/**`（SP-CH 独立）
- `pom.xml` / `package.json` 的生产依赖（不新增依赖）
- `.env`、密钥、真实令牌、真实口令、本机日志、崩溃日志、`target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/`
- 历史证据目录（`eval/results/` 既有目录、`loadtest/results/` 既有文件、`docs/` 既有报告）不得移动/重命名/删除

---

## 5. Acceptance criteria（可判定）

> 每条都要求「代码/接口/数据/文档」至少一处可机器验证；演示脚本与 JVM 测试至少各覆盖一次。基线数字以 `docs/STATUS.md` 与冻结时的 `mvnw verify` 为准；实现后只增不减。

**AC1 — 平台身份与权限边界**
- `POST /api/v1/support/ops/platform/tenants`：无 `X-Ops-Token` → 401；错误 token → 403；有效 ops token 但缺 `X-Platform-Operator` → 400，且 DB 无新租户/账号/激活列。
- 店铺 ADMIN JWT（即使 `role=ADMIN`）→ 403；AGENT/BUYER → 403；请求未出网关（biz-mock 无写）。
- 平台列表/状态/重发端点同样只认 ops token；平台页 `/platform/` 匿名可加载，但 API 调用仍按上述矩阵。
- 既有 `GET /api/v1/support/ops/tenants` 的「店铺 ADMIN 200 / 坐席 403 / ops token 200」**原样通过**；既有测试文件零改动。

**AC2 — 建店事务、重复 409、零文件写入**
- 合法请求 → 201；响应含 `tenantId`、`status=DRAFT`、`adminUsername`、一次性激活码与 `expiresAt`；明文码只出现一次。
- 同一 `tenantId` 再建 → 409 `tenant.exists`；非法 ID/域名/配额/空名称 → 400；错误信封与既有 `ApiError` 口径一致。
- 注入事务失败（测试 seam）→ 租户、账号、激活列全部回滚，计数与调用前一致；响应 5xx/502，不返回半成品。
- 建店/改状态/重发后 `git status --short` 不出现 gateway `application.yml`、`config/scenarios/*`、`static/**` 的改动（证明只写 DB）。

**AC3 — 首管理员激活、弱口令 400、冷启动**
- 建店响应后：DB 的 `activation_token_hash` 不等于明文码；日志/审计/响应头无明文码；`pending_activation=true`。
- `/auth/activate`：长度 <8、等于用户名/租户号、命中静态拒绝表 → 400，码不消费，账号仍 pending。
- 正确码 + 合格口令 → 200；`pending_activation=false`、`activation_used_at` 非空、token hash 清空；`/auth/login` 成功，JWT `role=ADMIN`、`tid` 正确；`/auth/me` 能力含 `staff`/`tenants`。
- 同码再用 → 409/410；过期码（测试时钟）→ 410；错码 → 400/401；未知租户/用户名 → 不泄露存在性的统一错误。
- **冷启动**：创建并激活后重启 gateway + biz-mock（或新 Spring 上下文）→ 原口令登录仍成功；不依赖 `IdentitySeedRunner`；在设置 `SHOPPILOT_IDENTITY_DEMO_PASSWORD` 的环境里，平台新建租户**不会**出现共享口令的 buyer/agent/admin 账号。
- 重发激活码（若保留端点）：旧码立即失效，新码可用；审计 `IDENTITY_ACCOUNT_ACTIVATION_REISSUED` 不含码。

**AC4 — 无需重启即时可见**
- 建店并启用 `T00x` 后，**不重启**网关：同一实例下一次 `GET /api/v1/support/store-catalog` 即包含该店；首页刷新出现卡片；`GET /api/v1/support/store-profile` 返回 DB 中的名称/主营；限流读取到新配额（可通过测试读数或限流行为验证）。
- 跨实例（若演示环境有两个网关）：≤5 秒可见；超过 5 秒仍不可见视为失败；文档写明 TTL 边界。
- 公共目录只含 `ACTIVE`；`DRAFT`/`DISABLED` 不出现；目录字段不含配额/guarantees/账号。
- 既有 T001–T004 仍可见（由 V16 回填 + seed 保持），首页不再硬编码。

**AC5 — 停用/未发布店铺不出现**
- 新建 `DRAFT` 租户：公共目录无、首页无卡、店铺资料 404、买家聊天准入拒绝（403/503，统一码）、不创建会话/工单；平台列表可见并可启用。
- `ACTIVE → DISABLED`：≤5 秒内公共目录消失、首页刷新无卡、店铺资料 404、买家聊天拒绝；`DISABLED → ACTIVE` 恢复。
- `static/index.html` 与 `static/console.html` 中不再有 T001–T004 店铺卡/fallback 的硬编码渲染（grep 断言；允许保留非渲染的示例注释/测试夹具）。
- 既有 T001–T004 `ACTIVE` 时仍正常出现，证明不是「一刀切隐藏」。

**AC6 — 员工列表与建坐席（跨租户隔离）**
- 租户 ADMIN `GET /auth/accounts` → 200，返回本租户 AGENT/ADMIN；不含买家；不含口令哈希/激活码。
- 租户 ADMIN `POST /auth/accounts`（AGENT）→ 201 + 一次性激活码；新坐席激活/登录成功；`/auth/me` 角色 `AGENT`，能力为 AGENT 集合（无 `staff`/`tenants`）；工作台侧栏无员工/租户入口。
- AGENT 调 `GET/POST /auth/accounts` → 403；BUYER → 403；租户 ADMIN 建 `ADMIN` → 400/403（本轮只允许平台建首管理员）。
- T001 的 ADMIN 看不到 T002 的员工；用 T002 的 accountId 直查 → 404（`@TenantId` 隔离），不泄露存在性。
- 新坐席创建审计 actor = 租户 ADMIN username，`authenticated=true`；激活审计 actor = 坐席 username，按 D3 子口径。

**AC7 — biz-mock 不可达 fail-closed**
- 停掉 biz-mock（或测试 seam 指向不可达）：平台建店/改状态/重发 → 502 `downstream.unreachable`；DB 无新行、无账号、无激活列；不写任何本地文件/缓存。
- 公共目录 → 502；首页显示错误态，**不显示**四张硬编码卡；店铺资料 → 502；新买家聊天准入 → 503 `tenant.catalog.unavailable`，不建会话/工单。
- 恢复 biz-mock 后，下一次请求成功；没有超过 TTL 的负缓存；重复建店仍按 409（若第一次确实成功）或 201（若第一次失败且已回滚）。
- `RateLimitService` 的默认 QPS 回退被明确记录为降载例外；测试不把该例外当成租户 ACTIVE 的证据。

**AC8 — 双迁移 / 单写源一致**
- H2 与 PG 迁移目录都恰好新增 V16，版本集合一致；`PostgresMigrationParityTest` 通过；`SchemaMigrationTest` 的既有断言不动，新增列存在断言通过；`ddl-auto=validate` 仍为 true。
- 既有 T001–T004 行迁移后 `status=ACTIVE`、`domain`/`business`/`guarantees` 回填（或按 D2 口径为空但不影响目录）；新租户 `DRAFT`；`users` 既有行 `pending_activation=false`。
- 建店事务只写 `tenants` + `users` + 激活列 + 审计；不写 gateway yml/scenario/static；`git status` 证明。
- DB 优先于静态副本：在测试中把 T001 的 DB 名称改掉，生产接线的 `StoreProfileService` 返回 DB 名称；既有 4 参构造器仍返回 yml 资料，保证既有测试不改断言。
- 若 D2 选「彻底删除静态副本」：application.yml 两块与 scenario pack 的 `stores/domain` 为零；测试按新行为改写且不弱化断言（owner 书面同意）。

**AC9 — 审计含具名 actor**
- 建店/启用/停用/创建账号/激活/重发各产生对应审计事件；`objectId`、`detail` 完整；平台 actor = `X-Platform-Operator`，`authenticated=false`；租户 ADMIN actor = JWT username，`authenticated=true`。
- 审计 detail/日志/响应头无激活码、口令、口令哈希、ops token；grep 断言。
- 审计按目标租户可查（`GET /api/audit` + `X-Tenant-Id`）；跨租户查不到；既有 `tenant_id not null` 语义不变。
- 平台建店时 `AuditService` 的显式租户重载不得让既有 `publish` 行为变化；既有审计测试通过。

**AC10 — 前端与静态入口**
- `/platform/` 匿名可加载（无 bearer），能列店、建店、启停、查看一次性激活码；token 只放内存；无新依赖。
- 首页动态目录；错误态不显示硬编码卡；console 无 fallback；工作台员工视图/激活页可用；ADMIN 可见员工，AGENT 不可见。
- `npm ci && npm run typecheck && npm test && npm run build` 在 `frontend-workspace` 全绿；`static/workspace/**` 重新生成并提交；`git status` 无未跟踪构建产物。
- `StaticEntryExemptionTest` 新增 `/platform/`、`/platform/index.html`、公共目录断言通过；既有断言不动；`/admin/tenants` 仍不被误放行。

**AC11 — 回归与禁面**
- `.\mvnw.cmd -B -ntp verify` 退出 0；测试数 > 967、suite 数 ≥163、0 failures / 0 errors / 0 skipped（以冻结时 `docs/STATUS.md` 为准，只增不减）。
- `git diff` 不含退款状态机、`WriteClaimGuard`、gold、阈值、`judge()`、覆盖率地板、`docs/contracts`（不存在）、`knowledge/**`、`.gitattributes` 的改动。
- 既有测试断言零改动：`OpsAuthorizationInterceptorTest`、`RoleGuardAndActorTest`、`StoreProfileServiceTest`、`TenantDomainRegistryTest` 不动；`StaticEntryExemptionTest`/`SchemaMigrationTest` 只加断言；新增测试文件均在 §4 清单内。
- `pom.xml`/`package.json` 无新增生产依赖；无手工 SQL；无 `.env`/密钥提交；无历史证据移动。

**AC12 — 3 分钟演示脚本**
- `pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1` 退出 0；3 分钟内完成 §9 的正常 + 失败路径；输出 `eval/results/platform-onboarding-<stamp>/summary.json`、`report.md`、`commands.log`。
- 脚本不写死任何口令/令牌；从环境变量读取 ops token/内部 token；缺变量时 exit 2 并点名变量，不假装跑过。
- 证据登记到 `docs/EVIDENCE.md`；脚本可重复运行（租户号唯一或明确的 409 失败路径），不依赖手工 SQL 清理。

---

## 6. Verification commands

> 全部在仓库根执行（Windows PowerShell 7；Linux/CI 用 `bash ./mvnw` 等价）。每条记录完整输出与退出码；实现方自评不算证据，Verifier 必须亲跑。

### 6.1 基线与工作区

```powershell
git rev-parse HEAD
git status --short
git diff --check
```

期望：HEAD 记录进证据；`git status --short` 只出现 §4 清单内的改动；`git diff --check` 无输出。

### 6.2 全量 JVM

```powershell
.\mvnw.cmd -B -ntp verify
```

期望：exit 0；tests > 967、suites ≥ 163、0 failures / 0 errors / 0 skipped（以冻结时 STATUS 为基线，只增不减）。

### 6.3 定向测试

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test "-Dtest=TenantCatalogServiceTest,TenantAdminControllerTest,AccountActivationServiceTest,IdentityAccountAdminTest,IdentitySeedIsolationTest,PlatformOnboardingIntegrationTest,AuditTenantLifecycleTest" "-Dsurefire.failIfNoSpecifiedTests=false"

.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test "-Dtest=PlatformTenantControllerTest,OpsPlatformAuthorizationTest,StoreCatalogControllerTest,AccountControllerActivationTest,AccountControllerStaffTest,ChatAdmissionTenantStatusTest,PlatformOnboardingHttpTest,TenantCatalogClientTest,StoreProfileServiceCatalogTest,TenantDomainRegistryCatalogTest,RateLimitServiceCatalogTest,StaticEntryExemptionTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

期望：exit 0；0 failures / 0 errors / 0 skipped。`-Dsurefire.failIfNoSpecifiedTests=false` 只用于避免根 reactor 其他模块无同名类时误报「无匹配」，不得掩盖真实失败。

### 6.4 文档真值 / 链接 / 覆盖率

```powershell
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_coverage.py
python scripts/check_doc_links.py
python scripts/verify_onepager.py
```

期望：全部 exit 0；数字由脚本重算，禁止手改分母。若某脚本在本机不存在，记录并说明，不得跳过不记。

### 6.5 前端

```powershell
cd frontend-workspace
npm ci
npm run typecheck
npm test
npm run build

cd ..\frontend-buyer
npm ci
npm run typecheck
npm test
npm run build
```

期望：全绿；`frontend-workspace` 构建产物更新到 `shoppilot-gateway/src/main/resources/static/workspace/**`；`git status` 无未跟踪产物。

### 6.6 PowerShell 语法

```powershell
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
```

期望：exit 0。

### 6.7 演示脚本（栈已起）

```powershell
pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1
```

期望：exit 0；3 分钟内完成 §9；证据落到 `eval/results/platform-onboarding-<stamp>/`；失败/降级路径必须实际执行或显式 skip 并标注，不得假装跑过。

### 6.8 卫生

```powershell
git diff --check
git status --short
```

期望：`git diff --check` 无输出；`git status --short` 只出现 §4 允许路径；无 `.env`、密钥、日志、崩溃日志、`target/`、历史证据改动。

---

## 7. Forbidden（任一发生即验收失败）

1. **不改/删/弱化既有断言来换通过**；既有 `OpsAuthorizationInterceptorTest`、`RoleGuardAndActorTest`、`StoreProfileServiceTest`、`TenantDomainRegistryTest` 零改动；`StaticEntryExemptionTest`/`SchemaMigrationTest` 只允许新增断言。
2. **不碰退款状态机、`WriteClaimGuard`、gold、阈值、分母、`judge()`、覆盖率地板**；不借本票改验收判据。
3. **不新增生产依赖**（Maven/npm）；不引入新的向量库/身份/邮件/前端框架。
4. **不手工 SQL**；不直接改 H2/PG 数据来「修」验收；演示清理不得用 SQL。
5. **不写死默认口令/共享口令**；平台新建租户不得获得 `IdentitySeedRunner` 的演示账号；契约与代码中不得出现示例密码。
6. **不提交 `.env`、密钥、真实令牌、激活码、口令哈希、本机日志、崩溃日志**；平台页 token 只放内存。
7. **不改 `docs/contracts` 六文件**（当前目录不存在；若出现也不得改）、`knowledge/**`、`.gitattributes`。
8. **不改 ADR 0004 / 0029 / 0056 / 0086 的结论原文**；只允许新增 ADR 0093。D4 若改变「租户=店铺」口径，必须先另立 ADR 覆盖 0004，本票停止。
9. **不把平台写端点挂在 `/api/v1/support/ops/tenants` 下**，不改既有 GET 的员工/ops 行为；必须使用新的平台专属前缀。
10. **不做 SP-CH**（容器渠道保存 500）；它是独立可选项，需另开票/扩契约。
11. **不移动/重命名/删除历史证据目录**；不清理 `target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/` 等本机目录。
12. **不在本草案轮 push/open PR**；草案只提交本文件（见 §12/交付说明）。

---

## 8. 风险与边界

### R1 — 三处写源收敛后的运行时传播
- **风险：** 目录 TTL 5s 内多实例短暂不一致；静态副本仍作为 T001–T004 回退，未来可能再次漂移；`StoreProfileService`/`TenantDomainRegistry`/`RateLimitService` 三个读取点如果只改两个，会出现资料与配额不同步。
- **缓解/验证：** 统一走 `TenantCatalogClient`；写后本实例主动失效；启动一致性校验（DB vs yml/pack）在测试中失败；AC4/AC8 断言；多实例边界写进 EVIDENCE。

### R2 — 双 Flyway 与既有数据
- **风险：** H2/PG 迁移语法差异；给既有行加 `not null default` 在 PG 大表上的锁/回填；`tenants` 既有 T001–T004 的 domain/profile 回填与 seed 重复；`SchemaMigrationTest` 只测 H2，PG 只测版本集合。
- **缓解/验证：** V16 两目录同版本、同语义；默认值回填；`PostgresMigrationParityTest` + `SchemaMigrationTest`；在干净 H2 与干净 PG 上各跑一次迁移（若本机 PG 不可用，记录边界，不假装通过）；AC8。

### R3 — 跨租户平台写口
- **风险：** 新平台前缀如果复用既有 `access.allowed()` 早退或挂到 `/ops/tenants` 下，店铺 ADMIN 可跨租户写；`X-Platform-Operator` 只是自报名字，审计不能证明到个人。
- **缓解/验证：** 平台前缀专用分支；AC1 的「店铺 ADMIN 403」必须由 MockMvc 证明请求未出网关；既有 GET 行为不动；D1-A 的自报限制写进 EVIDENCE，D1-B 作为后续票。

### R4 — 审计的租户域限制
- **风险：** `audit_event.tenant_id not null`，平台建店审计只能落到目标租户；平台没有一个跨租户账本，运营者要逐租户查；若 `AuditService` 在平台作用域直接 `publish` 会抛「缺租户」。
- **缓解/验证：** `publishForTenant` 显式租户重载；AC9 按目标租户查；平台审计大屏明确不在本轮；若 owner 要求平台账本，另开票。

### R5 — `IdentitySeedRunner` 给平台新租户塞演示账号
- **风险：** 当前 seed 遍历**所有**租户，只看 `buyer` 是否存在；平台新租户若没有 buyer，重启且设置了演示口令时会被塞入 buyer/agent/admin 共享口令账号，直接破坏首管理员/审计/口令红线。
- **缓解/验证：** seed 改为演示租户白名单/来源标记；AC3 的冷启动 + demo-password 环境断言；`IdentitySeedIsolationTest`；R5 必须实现，不能只写文档。

### R6 — fail-closed 的可用性代价
- **风险：** biz-mock 不可达时新买家会话 503、首页/资料 502；这会让「biz-mock 短暂抖动」变成产品面不可用；`RateLimitService` 的默认 QPS 回退与「租户 ACTIVE」是两件事，容易被误读为 fail-open。
- **缓解/验证：** §3.3 矩阵写清楚；AC7 区分写/读/准入/限流；owner 明确接受；若 owner 改为读路径降级，必须在契约中记录例外并改 AC7。

### R7 — 激活码丢失/投递
- **风险：** 明文码只出现一次；没有邮件/SMTP；丢了只能重发；重发端点若不加，首管理员会卡死；码在屏幕/剪贴板/日志的泄露面。
- **缓解/验证：** 重发端点（建议保留）+ 旧码立即失效；码哈希存储；日志/审计 grep 断言；TTL 7 天；演示脚本只打印一次并提醒。真实投递不在本轮。

### R8 — 演示可重复性与数据持久化
- **风险：** H2 默认重启清空、PG 持久化；固定 `T005` 第二次运行会 409；没有租户删除接口，手工 SQL 又被禁止；演示数据越积越多。
- **缓解/验证：** 演示脚本用唯一租户号（时间戳/随机后缀）；把 409 作为失败路径演示；文档写明「本轮不做删除」；不依赖 `/api/admin/demo/reset`（它不清租户）。

### R9 — 静态入口与公共目录的 401/构建陷阱
- **风险：** 新增 `/platform/` 若只加 `StaticEntryController` 不加 `AuthFilter.shouldNotFilter`，浏览器首访 401；公共目录端点若不放行，首页匿名 fetch 401；`StaticEntryExemptionTest` 的既有断言改动会违反禁面；前端产物不提交会导致 CI 字节检查失败。
- **缓解/验证：** 三处同时改（过滤器/控制器/测试）；AC10；`npm run build` 后提交 `static/workspace/**`；CI 子集跑前端构建。

### R10 — 场景包优先级与 DB 优先
- **风险：** 现有 `ScenarioPackService` 的 pack > yml 优先级若继续压在 DB 之上，平台新建的同名租户会被 pack 覆盖；启动时 pack 重复租户还会拒启。
- **缓解/验证：** DB 优先；pack 只对 DB 不存在的旧演示租户生效；启动一致性校验；`StoreProfileServiceCatalogTest`/`TenantDomainRegistryCatalogTest`；不在本轮删除 pack（除非 D2 条件裁决）。

### R11 — 限流配额的独立缓存
- **风险：** `RateLimitService` 原有 60s 缓存与目录 5s 不一致，新租户配额可能 60s 才生效；若直接改成 5s 又可能影响既有压测/测试读数。
- **缓解/验证：** 统一走 `TenantCatalogClient` 5s；写后本实例失效；保留默认 QPS 回退；`RateLimitServiceCatalogTest`；压测口径不在本票重跑，记录边界。

### R12 — 范围蔓延
- **风险：** 平台账号体系（D1-B）、多店铺（D4-C）、SP-CH、真实邮件下发、平台审计大屏、租户删除，任何一项被顺手做进来都会让 15-A1 失控。
- **缓解/验证：** §1.2 范围外 + §4 精确路径 + §7 禁面；新增需求先改契约/开票；Verifier 按 §4/§7 检查 diff。

---

## 9. 3 分钟演示脚本

> 目标：一条命令跑完正常链路 + 失败/降级路径；所有断言可机器读；不在脚本里写死任何口令/令牌。脚本文件：`scripts/verify-platform-onboarding.ps1`。

### 9.1 前置（0:00–0:20）

- 栈已起（gateway + biz-mock + 依赖）；环境变量：ops token、内部 token、演示管理员口令（仅用于既有演示账号，不用于平台新租户）、目标 base URL。
- 选择**唯一租户号**（例如 `T` + 时间戳后 4–6 位），避免重复运行 409；记录到 `summary.json`。
- 记录基线：`git rev-parse HEAD`、`git status --short`、当前公共目录/首页卡片数、`/api/audit` 可查性。
- 缺变量/栈不可达：exit 2 并点名变量，不假装跑过。

### 9.2 正常链路（0:20–2:10）

1. **（0:20–0:40）平台身份边界**：无 token 调平台建店 → 401/403；店铺 ADMIN JWT 调平台建店 → 403；有效 ops token + operator 名字 → 进入下一步。打印状态码。
2. **（0:40–1:00）建店**：`POST /platform/tenants` 创建 `T00x`（DRAFT）+ 首管理员；断言 201、响应含一次性激活码、公共目录**不含**该店；立刻重试同一 ID → 409。打印 `tenantId/status/activationExpiresAt`（**不打印明文码**到日志；脚本内部变量只用于下一步）。
3. **（1:00–1:25）首管理员激活/登录**：先用弱口令激活 → 400；再用合格口令 + 码 → 200；`POST /auth/login` → 200，`/auth/me` 显示 `ADMIN`/`staff`/`tenants`；打开工作台员工页。
4. **（1:25–1:50）启用与即时可见**：`POST /platform/tenants/{id}/status {ACTIVE}`；**不重启**，刷新首页 → 新卡片出现；`GET /store-catalog` 含该店；`GET /store-profile` 返回 DB 名称/主营；记录耗时（同实例应下一次请求即见）。
5. **（1:50–2:10）建坐席**：员工页创建 `agent` → 201 + 一次性码；坐席激活/登录；`/auth/me` 为 `AGENT`，侧栏无员工/租户入口；AGENT 调员工列表 → 403。打印能力集合。

### 9.3 失败 / 降级路径（2:10–2:50）

6. **（2:10–2:25）停用店铺**：`POST /status {DISABLED}`；≤5 秒内首页卡片消失、公共目录无、店铺资料 404、买家聊天准入拒绝；`ACTIVE` 恢复。打印状态码/耗时。
7. **（2:25–2:40）biz-mock 不可达**：停 biz-mock（或测试 seam 指向不可达）；平台建店/改状态 → 502，DB 无新行（通过内部只读计数或 API 证明）；公共目录 → 502；首页错误态（无硬编码卡）；新买家聊天 → 503。恢复 biz-mock，下一次请求成功。
8. **（2:40–2:50）只读审计**：用内部 token + 目标 `X-Tenant-Id` 查 `/api/audit`，打印 `TENANT_CREATED` / `TENANT_ACTIVATED` / `IDENTITY_ACCOUNT_CREATED` / `IDENTITY_ACCOUNT_ACTIVATED` 的 actor、`authenticated`、objectId；断言 detail 不含码/口令。

### 9.4 证据输出（2:50–3:00）

- `eval/results/platform-onboarding-<stamp>/summary.json`：租户号、各步骤状态码、目录/首页/资料读数、TTL 耗时、审计事件、失败路径结果。
- `report.md`：3 分钟步骤与结论；`commands.log`：实际命令与输出。
- 登记 `docs/EVIDENCE.md`；Verifier 独立复跑后在 `eval/results/platform-onboarding-verify-<stamp>/verdict.md` 出裁定（不采信实现方自评）。

### 9.5 演示边界（必须写进报告）

- 单实例 + 本机栈；多实例只声明「≤TTL」，不证明强一致。
- 真实邮件/短信投递、平台账号个人认证（D1-B）、多店铺（D4-C）、SP-CH、租户删除均不在本轮。
- 演示租户号唯一；不手工 SQL 清理；H2/PG 持久化差异按 RUNBOOK 说明。
- 失败路径若因本机环境无法执行（如无法停 biz-mock），脚本必须显式 skip 并标注，不得把 skip 写成 pass。

---

## 10. 需协调方 / owner 拍板的问题（随草案上报）

1. **D1：** 接受「ops token + 自报 operator 名字，审计 `authenticated=false`」作为 15-A1 的平台运营身份，还是本轮就做平台账号体系（D1-B）？后者需要扩契约、加迁移与平台账号生命周期。
2. **D2：** 接受 biz-mock 为唯一写源 + 5s TTL + 写路径硬 fail-closed 吗？biz-mock 不可达时新买家会话 503、首页/资料 502 的可用性代价是否可接受？若不可接受，读路径降级为例外并改 AC7。
3. **D3：** 激活码 TTL 7 天、重发端点、租户 ADMIN 只能建 AGENT、激活审计 `authenticated=false`，这四项是否确认？首管理员用户名由平台指定还是系统生成？
4. **D4：** 确认严格保持「租户 = 唯一隔离单位；店铺只是电商域业务叫法；平台不是租户」吗？若未来要 1:N 店铺，是否另立 ADR，本票不做？
5. **范围：** 15-A1 是否包含最小平台页 `/platform/`，还是只做 API + 复用 `console.html`？本契约按「包含最小平台页」写；若 owner 只要 API，§4.8/AC10 可缩减。
6. **编号：** 新 ADR 用 0093、新票用 `issues/248-b15-sp-platform-onboarding.md`（当前 tracker 最高 247）是否确认？
7. **SP-CH：** 确认本轮不做、不阻塞 15-A1；若要做，另开票/扩契约。

---

## 11. 契约修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-14 | 草案 v0.1 | 只读勘察完成；复核 B14 四条 SP-3 caveat（全部仍成立，措辞修正第 4 条）；新增审计租户域/`AuthFilter` 不校验状态/V15 占用/`docs/contracts` 不存在四条约束；D1–D4 给出候选、代码影响、推荐与联动表（全部「待裁决」）；§3 按推荐项写主路径并标注联动；§4 精确到文件；§5 AC1–AC12 覆盖任务书全部必含项；§6 命令；§7 禁面；§8 风险；§9 3 分钟演示 | 本阶段任务书；HEAD `0d9790c` 实测；`origin/main` 对照 |

> 冻结后任何口径/路径/AC 变更都必须追加一行，写明原因与影响；不得静默改写。本草案轮只提交本文件，不实现产品代码。

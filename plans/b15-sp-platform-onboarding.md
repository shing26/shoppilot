# B15-SP 契约：平台建店 → 首管理员 → 登录 → 建坐席

> **状态：v1.0 冻结契约（2026-12-14）。** 本文件只做只读勘察与契约收敛；未改产品代码、未加依赖、未起长驻服务、未跑写数据脚本、未开 PR。
> **基线：** 草案 v0.1 提交 `fcab2f3`；本轮核实基线仍为该提交，工作区仅有两处与本票无关的既有改动（`.mvn/wrapper/maven-wrapper.properties`、`mvnw.cmd`），不提交它们。本文所有行号均在对应 HEAD 上实测复核。
> **裁决依据：** owner 2026-12-14 书面裁决（item 202 / 消息 `e3186`）。D1–D4 已定：**D1 = 新增平台级角色与账号（具名、平台令牌、平台审计 `authenticated=true`）；D2 = biz-mock 唯一写源 + fail-closed；D3 = 一次性口令/邀请 + 员工列表；D4 = 严格保持「租户=店铺、平台不作租户」**。草案里 D1-A（ops token + 自报 operator）**已被否决，不得实现**。
> **交付范围：** 15-A1，即 **SP-3（平台建店 → 店铺可见）+ SP-4（首管理员 → 登录 → 建坐席）合成一条链**。SP-CH（容器渠道连接保存 500）是可选独立 S，不是前置，不阻塞本契约（见 §1.2）。
> **编号核实（本轮实测）：** `docs/adr/` 最高 `0092-knowledge-publish-immediate.md` → 新建 **ADR 0093**；`.scratch/shoppilot-mvp/issues/` 最高 `247-b14-sp-knowledge-publish.md` → 新建 **票 248**；`db/migration` 与 `db/migration-postgresql` 最新均为 `V15__knowledge_publish_state.sql` → 新增 **V16**（一份迁移同时覆盖平台账号、租户资料、激活列、平台审计）。

---

## 0. 一句话

让平台运营者用**独立平台账号登录**，从「没有建店入口、没有平台身份、没有首管理员下发」走到一条可演示、可验证的链：**平台账号登录 → 平台建店（默认未发布）→ 下发首管理员一次性邀请码 → 首管理员设置口令并登录 → 店铺启用后首页/买家端无需重启即可见 → 首管理员建坐席、坐席登录进工作台**；租户/店铺资料收敛到 biz-mock 单一写源，biz-mock 不可达时写路径与读路径按已裁决矩阵 fail-closed。平台身份是独立账号域，**不是租户、不是第四个 `UserRole`**；所有业务动作审计具名且 `authenticated=true`。

---

## 1. 目标与范围

### 1.1 目标（15-A1 一条链）

1. **平台账号（D1-B）**：平台运营者用独立账号登录，拿平台令牌；令牌与租户令牌分轨，审计记为具名 operator 且 `authenticated=true`。
2. **SP-3 建店**：平台运营者创建租户（店铺），填写名称、行业域、配额与首管理员用户名；创建后默认 `DRAFT`（未发布），不出现在首页/买家端/公共目录。
3. **SP-4 首管理员**：创建租户的同一事务内创建首管理员账号，返回**一次性邀请码**（只出现一次，库里只存哈希）；首管理员用邀请码设置口令并登录，不依赖启动 seed、不依赖重启。owner 口径「一次性口令/邀请」与本方案**等价**：邀请码是服务端签发、绑定单个账号、单次使用的设密凭证，不是初始口令，也不是共享口令。
4. **店铺启用**：平台把租户从 `DRAFT` 置 `ACTIVE`；首页店铺卡片、公共店铺目录、店铺资料/行业域/配额在**无需重启**的情况下对同一网关实例立即可见（跨实例 ≤5 秒，见 §3.3）。
5. **建坐席**：首管理员在工作台「员工」页看到员工列表，创建坐席（AGENT）并拿到一次性邀请码；坐席设密、登录，拿到 AGENT 能力面（无员工/租户管理入口）。
6. **失败与边界**：重复租户号 409、非平台身份 403、弱口令 400、biz-mock 不可达 fail-closed、停用/未发布店铺不出现、审计具名且 `authenticated=true`。

### 1.2 范围内 / 范围外

**范围内（本契约只覆盖这些）：**

- 平台侧：平台账号表与登录/令牌生命周期（签发、验签、过期、停用/改密撤销）、一次性 bootstrap、平台专属前缀、平台审计账本、建店、启用/停用、首管理员邀请码、员工列表与建坐席。
- 数据侧：租户/店铺资料/行业域/配额的单一写源与运行时传播（D2-A）；H2 + PostgreSQL 双 Flyway 迁移 V16。
- 产品面：平台页 `/platform/`（带登录）、首页店铺卡片动态化、调试台去掉硬编码回退、工作台员工页与邀请码激活页。
- 审计：平台动作写平台审计账本；租户内动作写既有租户审计；两者 actor 都具名且 `authenticated=true`。
- 验证：JVM 测试、前端 typecheck/test/build、文档真值门禁、3 分钟演示脚本。

**范围外（明确不做，见 §7）：**

- **SP-CH（容器渠道连接保存 500）不在本契约。** `docker-compose.yml:333` 把 `./config` 只读挂载到 `/workspace/config:ro`，而 `ChannelConnectionStore.java:251` 用 `Files.writeString` 写 `channels.json`，`ChannelAdminController.save` 只捕获 `IllegalArgumentException`，`IOException` 直接 500；`docs/CHANNEL_CONNECTIONS.md:28` 又写「保存后重启容器即生效」，与只读挂载矛盾。SP-CH 不是 SP-3 前置；若 owner 要本轮带做，必须另开票/扩契约。
- 退款/审批/工单状态机、`WriteClaimGuard`、资金动作。
- 真实邮件/SMTP 下发邀请码、找回口令、MFA、SSO、跨平台身份统一、平台账号自助注册（ADR 0056/0086 非目标原样保留）。
- 多店铺租户（1 租户 : N 店铺）、平台作为租户、第四个 `UserRole`、平台级审计大屏 UI（平台审计只提供可查询账本与演示读数）。
- 租户删除/物理删除、租户改名/改号、员工删除、平台账号删除（只停用）。
- 多实例强一致证明（本机单实例 + TTL 语义；多实例只声明「≤5 秒可见」）。
- 平台令牌 refresh/轮换：本轮平台 access 令牌 15 分钟，过期重新登录；复用既有租户 refresh 体系会引入平台租户化，不做（见 §10.4）。

### 1.3 现状勘察结论（当前 HEAD 可机器复核）

#### 1.3.1 B14 对抗复核的四条 SP-3 caveat 逐条复核

| # | B14 caveat | 当前 HEAD 实测证据 | 结论与 v1.0 处置 |
| --- | --- | --- | --- |
| 1 | **没有平台角色；店铺 ADMIN 可能跨租户写** | `UserRole` 只有 `BUYER/AGENT/ADMIN`，注释明写角色不是授权层级；`Capabilities.ADMIN_CAPABILITIES` 含 `TENANTS`；`OpsAuthorizationInterceptor` 把 `/api/v1/support/ops/tenants` 列为管理员专属面，`OpsController.tenants()`（`OpsController.java:299-308`）只做 `access.allowed() \|\| adminOnly()`；`RoleGuardAndActorTest` 固定「店铺 ADMIN 可枚举全部租户 200 / 坐席 403 / ops token 200」。 | **仍成立。** v1.0 用**独立平台账号 + 平台专属前缀 `/api/v1/support/platform/**`**，不复用 `/ops/tenants`；既有 GET 行为与测试零改动。 |
| 2 | **SP-3 单独做只是空壳** | `IdentityService.register`（`:106`）固定写 `UserRole.BUYER`（`:115`）；`createRoleAccount`（`:164`）无 HTTP 暴露；`IdentitySeedRunner`（`@Order(20)`，`:36`）只在启动时跑，`shoppilot.bizmock.identity.demo-password` 为空直接跳过（`:48-52`），遍历所有租户，若 `buyer` 不存在就建 buyer/agent/admin 共享演示口令账号（`:82-91`）；`AccountController.requireAdmin`（`:229`）要求已存在 ADMIN；无账号列表/建员工端点。 | **仍成立。** 建店事务同时建首 ADMIN + 邀请码；seed 收窄为演示租户白名单（§3.4、R5）。 |
| 3 | **三处写源、无传播契约** | ① biz-mock `tenants`（V1；`SeedRunner.java:63-66`、`:76-77` T001–T004）只有 id/name/rate_limit_qps；② gateway `application.yml` `tenant-domains`（`:178-184`）/ `store-profiles`（`:188-205`）与启动期加载的 `config/scenarios/*.json`（pack > yml）；③ `static/index.html:432-435` 四张硬编码卡、`static/console.html:371-372` 硬编码 fallback。`RateLimitService.TENANT_QUOTA_TTL=60s`（`:37`）、`:155` 拉 `/api/admin/tenants`。`StoreProfileProperties.java:10-12` 自承「改一边就要改另一边」。 | **仍成立。** v1.0 按 D2-A 收敛到 `tenants` 单写源 + 5s 目录 TTL + 静态动态化；fail-closed 矩阵见 §3.3。 |
| 4 | **`nav.ts` 有 tenants 能力但无导航/视图；静态页硬编码** | `frontend-workspace/src/lib/nav.ts:39` 的 `KNOWN_CAPABILITIES` 含 `tenants`，`NAV_ITEMS` 只有 7 个视图；`frontend-workspace/src/api.ts:28` 注释明写「`tenants` 目前没有工作台入口」。 | **仍成立（措辞修正）。** 不是「完全没有消费」，而是有能力常量、无导航项与视图；平台页与员工页必须新增。 |

#### 1.3.2 v1.0 新增的实现约束

- **平台令牌必须分轨且可验。** 现有 `JwtService.issue(...)` 全部带 `tid`，`verify` 在 `tid` 为空时返回 `Optional.empty()`（`:120-126`）；`TenantContext.Identity` 要求 tenant。`UserRole.java` 注释明写「加第四个角色会静默失效」。D1-B 的可行实现是**并行新增平台身份分支**：`JwtService.issuePlatform/verifyPlatform` + `PlatformContext`，`AuthFilter` 按路径前缀二选一验签；**不改**既有 tenant 令牌语义、不改 `UserRole`、不把平台写成租户（§2.1）。
- **审计双账本。** `audit_event.tenant_id` 在 `V5__audit_event.sql:15` 为 `not null`，`AuditService.publish` 用 `TenantContextHolder.tenantId()`（缺失即抛），`AuditController` 按 `@TenantId` 过滤。平台动作在平台作用域没有 tenant，因此新增 `platform_audit_event`（无 tenant_id，平台作用域）；租户内动作仍写 `audit_event`（显式租户重载）。两者 actor 都具名且 `authenticated=true`。
- **平台账号的创建与初始凭证。** 仓库没有默认口令（ADR 0029）。v1.0 用**一次性 bootstrap**：仅在平台账号表为空时，`POST /auth/platform-bootstrap` 用既有 `X-Ops-Token` 换取创建第一个具名平台账号（口令由调用方提供，不入库明文、不写契约示例）；此后该端点恒 409，ops token 不能再用于任何平台业务写。
- **`AuthFilter` 不校验租户存在/状态**（`:43-62` 只放行静态/auth，`:65-88` 验签后写 `TenantContext`）。「停用店铺不出现」必须在公共目录/店铺资料/聊天准入各自收口，不能假设登录层已挡。
- **V15 已占用，V16 空闲。** 两目录最新均 `V15__knowledge_publish_state.sql`；`PostgresMigrationParityTest` 要求版本集合一致。V16 同时建平台账号/平台审计表、扩展 `tenants`、扩展 `users`。
- **`docs/contracts` 在本仓不存在**（`ls docs/contracts` 失败）。任务书点名的「六文件」仍列为禁面；若后续出现，不得改。
- **编号已核实**：ADR 0093 / 票 248 / 迁移 V16（见文首）。

### 1.4 约束与术语（不得自行改写）

- **租户 / 店铺 / 平台（ADR 0004 + `CONTEXT.md:59-65`）**：租户是数据隔离、缓存分区、限流配额与政策归属的**唯一单位**；「店铺」只是电商域里租户的业务叫法，酒店这类非零售租户不叫店；平台是运营方，**不是租户**。v1.0 不新增第二个隔离单位，不改写定义；平台账号表没有 `tenant_id`，平台审计表没有 `tenant_id`。
- **账号（`CONTEXT.md:142-143`）**：用户名按 `(租户, 用户名)` 唯一；平台运营者账号按 `(platform)` 唯一，二者分表、分登录口、分令牌，不共用命名空间。
- **角色不是授权层级**：`BUYER/AGENT/ADMIN` 保持不变；平台运营者是 `scope=PLATFORM` 的独立身份类型，不是第四个角色，也不进 `Capabilities` 的租户角色映射。
- **ops token 不是用户身份（ADR 0058）**：仅用于一次性 bootstrap；禁止用 `X-Platform-Operator` 自报名字，禁止把 ops token 写进审计/日志。
- **口令红线（ADR 0029 / 0056 / 0086）**：仓库无默认口令；非 loopback 默认凭证必须启动失败；邀请码是服务端签发、逐账号随机、单次使用的设密凭证，**不是初始口令、不是共享口令、不是找回口令**。
- **决策先例（ADR 0033 / 0092）**：v1.0.0 冻结后新功能需所有者政策覆盖。实现轮先新增 `docs/adr/0093-platform-onboarding-and-tenant-catalog.md`，写明 D1–D4 裁决与「不改 0004/0029/0056/0086 原文」；不自行改写既有 ADR。
- **真值门禁**：`docs/STATUS.md` 由脚本生成；README/STATUS 数字不得手改分母；`docs/EVIDENCE.md` 登记可复跑产物；历史证据目录不得移动/删除。

---

## 2. Owner 裁决记录（已冻结，不再是待裁决）

> 来源：owner 2026-12-14 书面裁决（item 202 / `e3186`）。四项裁决均为最终口径；草案中的「待裁决」「推荐项」表述在 v1.0 全部作废。

| 编号 | 裁决 | 本契约落实位置 |
| --- | --- | --- |
| **D1** | **新增平台级角色与账号**：独立于租户、具名 actor、平台令牌、平台审计 `authenticated=true`；否决草案 D1-A 的 ops token + 自报 operator | §2.1、§3.1、§3.7、§4.2–4.7、§5 AC1/AC9/AC13、§6.3、§9 |
| **D2** | **biz-mock 唯一写源 + fail-closed**（草案 D2-A）；owner 明确接受读路径「biz-mock 不可达 → 新买家会话 503」的可用性取舍 | §2.2、§3.3（矩阵标注）、§5 AC4/AC5/AC7、§8 R6 |
| **D3** | **一次性口令/邀请 + 员工列表**（草案 D3-A）；确认与一次性邀请码方案等价 | §2.3、§3.4、§5 AC3/AC6 |
| **D4** | **严格保持「租户=店铺、平台不作租户」**（草案 D4-A） | §2.4、§3.2、§3.6、§5 AC8/AC10 |

### 2.1 D1 — 平台级角色与账号（已裁决：D1-B）

**owner 口径：** 平台运营者是有账号、可登录、可吊销到个人的独立身份；审计 actor 具名且 `authenticated=true`；平台不是租户；既有 `UserRole` 语义不变。

**可行性判定：可行。** 不需要把平台塞进租户，也不需要第四个 `UserRole`，代价是认证层增加**一条并行分支**：

1. **身份类型分离**：新增 `PlatformContext`（`operatorId`、`username`、`conversationId`、`passwordVersion`），与 `TenantContext.Identity` 并存；`AuthFilter` 按路径前缀决定验哪一支：`/api/v1/support/platform/**` 只认平台令牌，其余路径只认租户令牌；平台令牌在任何租户路径上 401，租户令牌在任何平台路径上 401。
2. **令牌分轨**：`JwtService` 新增 `issuePlatform(operatorId, username, passwordVersion)` 与 `verifyPlatform(token, conversationId)`；平台令牌 claim 含 `typ=access`、`scope=PLATFORM`、`sub=operatorId`、`usr=username`、`pv`，**不含 `tid`/`cid`**。既有 `verify` 保持原签名与原行为（对 `scope=PLATFORM` 显式返回空，防止误收）。平台令牌 15 分钟，过期重新登录；没有 refresh（见 §10.4）。
3. **账号与生命周期**：`platform_operators` 表 + `platform_audit_event` 表（V16）；平台登录走 BCrypt + 5 次失败锁定 15 分钟（与 `IdentityService` 同参数）；停用或改密使令牌在 ≤5 秒内失效（平台请求经 `PlatformOperatorClient` 读服务端 status/passwordVersion 并短 TTL 缓存）。
4. **一次性 bootstrap**：表为空时 `POST /auth/platform-bootstrap`（`/auth/` 已被 `AuthFilter` 放行）凭 `X-Ops-Token` 创建首个具名 operator；口令只由调用方提供、BCrypt 入库；表非空后恒 409。此端点创建的审计 actor = 新建 operator 用户名、`authenticated=true`（ops token 是已验证的平台凭证），`detail.method=bootstrap`。**ops token 不得用于任何其它平台动作**。
5. **具名审计**：平台动作由 `PlatformContext.username()` 署名，`X-Actor-Authenticated: true` 传入 biz-mock；biz-mock 同时写 `platform_audit_event`（平台账本）与目标租户的 `audit_event`（如适用）。租户 ADMIN/AGENT 动作的 actor 仍取自已验签 JWT username，`authenticated=true`。邀请码激活按 D3 视为服务端签发的可校验一次性凭证，actor = 账号 username、`authenticated=true`（与 ops token 自报不同，见 ADR 0093）。
6. **平台页 `/platform/`**：保留匿名静态入口，但页面内是**平台账号登录表单**（operator 用户名 + 口令），不是 ops token 输入框；登录成功后令牌只放内存。

**被否决候选（不得实现）：** `X-Ops-Token` + `X-Platform-Operator` 自报（草案 D1-A，审计 `authenticated=false`，与裁决冲突）；保留租户 `TPLAT` 用其 ADMIN 当平台运营者（与 ADR 0004 冲突）；把平台令牌塞进 `UserRole`（与 `UserRole.java` 注释和既有能力映射冲突）。

### 2.2 D2 — 唯一写源与 fail-closed（已裁决：D2-A）

**owner 口径：** biz-mock `tenants` 是店铺存在性/名称/行业域/资料/配额的**唯一写源**；网关 5s 目录缓存；静态页动态读取；写路径硬 fail-closed；读路径「biz-mock 不可达 → 新买家会话 503、公共目录/店铺资料 502」是**经 owner D2 裁决明确接受的可用性取舍**，不是待确认项。

- 不再写 gateway yml/scenario pack/静态 HTML；旧 T001–T004 的 yml/pack 仅作 DB 无记录时的兼容回退，DB 有记录时 DB 胜出。
- 平台写响应后本实例主动失效目录缓存；其它实例 ≤5 秒。
- `RateLimitService` 的默认 QPS 回退是既有降载语义，明确列为例外；它不构成「该店 ACTIVE」的授权证据。

### 2.3 D3 — 一次性口令/邀请 + 员工列表（已裁决：D3-A）

**owner 口径等价性确认：** 「一次性口令/邀请」与草案 D3-A 的**一次性邀请码**等价——都是服务端签发、绑定单账号、单次使用、只让持有人**设置自己的口令**的凭证；不是初始口令（不预先生成可登录口令），不是共享/默认口令（ADR 0029 红线），不走找回口令流程（ADR 0056/0086 非目标）。

- 建店事务内创建首 ADMIN 并生成邀请码；租户 ADMIN 只能建 AGENT；员工列表只读本租户；重发邀请码使旧码立即失效。
- 邀请码 32 字节 CSPRNG → Base64URL，DB 只存 SHA-256，TTL 7 天，单次使用；码不进日志/审计/响应头。
- 激活成功写审计 `IDENTITY_ACCOUNT_ACTIVATED`，actor = 账号 username、`authenticated=true`（一次性邀请码是服务端可校验凭证）。

### 2.4 D4 — 「租户 = 店铺、平台不作租户」（已裁决：D4-A）

**owner 口径：** 严格保持 ADR 0004 + `CONTEXT.md:59-65`。一个租户 = 一个业务主体（电商域叫店铺，酒店域不叫店）；`domain` 区分 ECOMMERCE/HOTEL；平台账号与平台审计都没有 `tenant_id`；不新增 `shop` 实体、不引入第二个隔离单位、不把平台当租户。未来若要做 1:N 店铺，另立 ADR 覆盖 0004，本票不做。

---

## 3. 方案主路径（按已冻结的 D1-B / D2-A / D3-A / D4-A）

### 3.1 平台身份与权限（D1-B）

**平台专属前缀：** `/api/v1/support/platform/**`（与租户 ops 面 `/api/v1/support/ops/**` 完全分离）。

**令牌与路径矩阵：**

| 请求路径 | 接受的凭证 | 上下文 | 其它凭证 |
| --- | --- | --- | --- |
| `/api/v1/support/platform/**` | 平台 access token（`scope=PLATFORM`） | `PlatformContext`（不写 `TenantContext`） | 租户 JWT / ops token → 401/403 |
| `/api/v1/support/ops/**`（既有） | 既有 ops token / 租户 ADMIN JWT | `TenantContext`（既有） | 平台令牌 → 401 |
| `/auth/platform/login`、`/auth/platform-bootstrap` | 无 bearer（`AuthFilter` 对 `/auth/` 放行，端点自己校验） | 无 | 口令 + ops token |
| `/`、`/platform/`、`/api/v1/support/store-catalog` | 匿名 | 无 | 精确加入 `shouldNotFilter` |

**平台端点：**

| 方法 | 路径 | 用途 | 成功 | 主要失败 |
| --- | --- | --- | --- | --- |
| POST | `/auth/platform-bootstrap` | 表为空时凭 `X-Ops-Token` 建首个平台账号 | 201 | 400/403/409（表非空）/502 |
| POST | `/auth/platform/login` | 平台账号 → 平台令牌 | 200 | 400/401/429/502 |
| GET | `/api/v1/support/platform/tenants` | 列全部租户（含 DRAFT/DISABLED） | 200 | 401/403/502 |
| POST | `/api/v1/support/platform/tenants` | 建店 + 首管理员 + 邀请码 | 201 | 400/401/403/409/502 |
| POST | `/api/v1/support/platform/tenants/{tenantId}/status` | `ACTIVE`/`DISABLED` | 200 | 400/401/403/404/502 |
| POST | `/api/v1/support/platform/tenants/{tenantId}/accounts/{accountId}/activation` | 重发首管理员邀请码 | 200 | 403/404/410/502 |
| GET | `/api/v1/support/platform/operators/me` | 回读 operator（用于短 TTL 状态/版本校验） | 200 | 401/403/502 |
| POST | `/api/v1/support/platform/operators/{id}/status` | 停用/启用平台账号 | 200 | 401/403/404/409 |
| POST | `/api/v1/support/platform/operators/{id}/password` | 改平台账号口令（递增 `password_version`） | 200 | 401/403/404 |
| GET | `/api/v1/support/platform/audit` | 读平台审计账本（按 action/operator 过滤） | 200 | 401/403/502 |

**权限守卫：** 新增 `PlatformAuthInterceptor` 注册在 `/api/v1/support/platform/**`：要求 `PlatformContext` 存在；每请求经 `PlatformOperatorClient` 校验 operator `status=ACTIVE` 且令牌 `pv` 等于服务端 `password_version`（5s TTL）；不一致 → 401 并要求重新登录。既有 `OpsAuthorizationInterceptor` 的 `/ops/**` 规则与既有断言零改动。

**平台页：** `/platform/` 匿名静态入口（截图/演示用），页面内是平台账号登录表单；令牌只放内存，不写 localStorage；入口三处同时改：`AuthFilter.shouldNotFilter`、`StaticEntryController` 的 `/platform`/`/platform/` 转发、`StaticEntryExemptionTest` 只加断言。

### 3.2 建店（D2-A / D3-A / D4-A）

**请求（平台令牌）：**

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

- `tenantId`：`^T[0-9]{3,6}$`，不得重复；重复 → 409 `tenant.exists`。
- `name`：1–64 字符非空白；`domain`：`ECOMMERCE|HOTEL`；`rateLimitQps`：1–10000。
- `adminUsername`：沿用 `IdentityService.validateUsername`；`(tenant, username)` 唯一。
- `adminDisplayName`：可空，空则用 username。

**事务步骤（biz-mock 本地事务，全部具名 actor）：**

1. 插入 `tenants`：`status=DRAFT`、`domain`、`business`/`guarantees`（可空）、`rate_limit_qps`。
2. 插入首 ADMIN `users`：`role=ADMIN`、`pending_activation=true`、随机不可用口令哈希（不返回）、`activation_token_hash`、`activation_expires_at=now+7d`、`activation_issued_at=now`。
3. 租户审计 `TENANT_CREATED`（`objectId=tenantId`，actor=platform operator username，`authenticated=true`，detail 含 `domain/status= DRAFT/adminUsername`，**不含邀请码**）。
4. 租户审计 `IDENTITY_ACCOUNT_CREATED`（`objectId=accountId`，actor=platform operator username，`authenticated=true`，detail 含 `role=ADMIN/method=activation_code`）。
5. 平台审计 `PLATFORM_TENANT_CREATED`（`objectId=tenantId`，actor=platform operator username，`authenticated=true`，detail 含 `domain/status`）。
6. 提交后响应返回租户视图 + `activation: {username, code, expiresAt}`；明文 code 只这一次返回。

任一步失败 → 整体回滚，502/5xx 统一错误信封；不写 gateway yml/scenario/static。

**V16 数据模型（H2 + PG 同版本同语义）：**

| 表 | 新增 | 说明 |
| --- | --- | --- |
| `tenants` | `status varchar(16) not null default 'ACTIVE'` | T001–T004 回填 `ACTIVE`；新租户显式 `DRAFT` |
| `tenants` | `domain varchar(16) not null default 'ECOMMERCE'` | T004 回填 `HOTEL` |
| `tenants` | `business varchar(255)`、`guarantees varchar(512)` | 可空；guarantees 不进 Prompt |
| `tenants` | `updated_at timestamp(6) with time zone` | 排障/排序；可空 |
| `users` | `pending_activation boolean not null default false` | 既有行回填 false |
| `users` | `activation_token_hash varchar(64)` | SHA-256 hex；明文不落库 |
| `users` | `activation_expires_at`、`activation_issued_at`、`activation_used_at`（timestamptz） | TTL/重发/单次使用 |
| `platform_operators`（新表） | `id`、`username unique`、`display_name`、`password_hash`、`password_version int default 0`、`status`、`failed_attempts`、`locked_until`、`created_at`、`updated_at` | **无 `tenant_id`**；平台账号不是租户账号 |
| `platform_audit_event`（新表） | `event_id pk`、`schema_version`、`action`、`object_type`、`object_id`、`actor varchar(64) not null`、`actor_authenticated boolean not null`、`detail`、`occurred_at`；唯一索引 `(event_id)` | **无 `tenant_id`**；具名 actor 且 `authenticated=true` |

### 3.3 店铺资料 / 域 / 首页目录同源与运行时传播（D2-A）

**权威链：**

```
平台令牌写 → biz-mock tenants（唯一写源）
                ↓ GET /api/admin/tenants/catalog（内部 token，平台作用域）
         gateway TenantCatalogClient（TTL 5s，写后本实例主动失效）
                ↓
 StoreProfileService / TenantDomainRegistry / RateLimitService / 公共目录 / 首页
```

**读取优先级：** ① DB 有该租户 → DB 值胜出；② DB 无但 yml/scenario pack 有（T001–T004）→ 兼容回退；③ 都没有 → 不追加资料、`UNKNOWN`、店铺资料 404。启动做 DB vs 静态副本一致性校验，漂移告警/测试失败，不静默取静态。

**公共目录：** `GET /api/v1/support/store-catalog` 匿名精确放行，只返回 `ACTIVE` 的 `{tenantId,name,domain}`；首页动态渲染，加载/空/错误三态；错误态**不显示四张硬编码卡**。`console.html` 保留员工/ops 读店铺列表，删 fallback。

**店铺资料：** `GET /api/v1/support/store-profile` 从已验签租户上下文取 tenant；`ACTIVE` 200，`DRAFT/DISABLED` 404，目录不可达 502。

**聊天准入：** `ChatAdmission.check` 在限流前查目录：`ACTIVE` 放行；非 `ACTIVE` 拒绝；目录不可达 → 503 `tenant.catalog.unavailable`，不建会话/工单。保留既有 4 参构造器供测试兼容，生产用 5 参。

**fail-closed 矩阵（owner D2 裁决已接受，不是待确认项）：**

| 面 | biz-mock 可达 | biz-mock 不可达 | 裁决标记 |
| --- | --- | --- | --- |
| 平台建店/改状态/重发邀请码 | 按事务 | **502，零副作用**；不写文件/缓存 | D2 已裁决 |
| 公共目录 | 200（仅 ACTIVE） | **502**；首页错误态，无静态回退 | D2 已裁决 |
| 店铺资料 | 200（ACTIVE）/404 | **502** | D2 已裁决 |
| 新买家会话准入 | ACTIVE 放行；非 ACTIVE 拒绝 | **503**；不建会话/工单 | **owner D2 明确接受的可用性取舍** |
| 租户限流配额 | 目录值 | 默认 QPS 回退（明确例外：降载语义，不是授权判断） | D2 已裁决 |
| 平台页列表/平台审计 | 200 | 502 + 错误文案 | D2 已裁决 |

> 读路径 503/502 带来的可用性代价记入 `docs/EVIDENCE.md` 与 §8 R6；实现轮不得自行改回静态 fail-open。

### 3.4 首管理员与员工列表（D3-A）

**状态机（不新增 `UserRole`）：**

```
[建店事务] 首 ADMIN: pending_activation=true, activation_token_hash=H(code)
   │  POST /auth/activate（tenantId+username+code+newPassword）
   ├─ 码错/过期/已用 → 400/410/409；账号仍 pending
   ├─ 弱口令 → 400；账号仍 pending，码不消费
   └─ 成功 → password_hash=新口令, pending_activation=false,
             activation_used_at=now, token_hash=null
                │
                └─ POST /auth/login → 租户 JWT（tid/role=ADMIN/accountId/username）→ 工作台
```

**员工（租户 ADMIN）：** `GET /auth/accounts` 列本租户 AGENT/ADMIN（不含买家/哈希/邀请码）；`POST /auth/accounts` 只建 AGENT，返回一次性邀请码；`POST /auth/accounts/{id}/activation` 重发并作废旧码；既有 `/status`、`/role` 口径不变。

**弱口令（400）：** 长度 <8；等于 username 或 tenantId（忽略大小写）；命中静态弱口令拒绝表。契约与代码不得出现示例口令。

**邀请码：** 32 字节 `SecureRandom` → Base64URL；DB 只存 SHA-256；TTL 7 天；单次使用；重发覆盖旧 hash。激活不自动签发会话，走普通登录。

**seed 隔离：** `IdentitySeedRunner` 只对 T001–T003 演示白名单播种；T004 与平台新建租户不获得共享演示账号。

**前端：** `Capabilities` 加 `STAFF`（仅 ADMIN 前端投影）；`WorkspaceView` 加 `staff`；工作台新增「员工」视图与激活页；AGENT 无员工/租户入口。

### 3.5 配额（D2-A）

`RateLimitService` 租户配额改从 `TenantCatalogClient` 读取（5s TTL，写后本实例失效）；保留目录不可达时的默认 QPS 回退并明确为降载例外；旧 `TENANT_QUOTA_TTL=60s` 不再作为生产路径，保留旧构造器/字段仅供测试兼容。

### 3.6 租户状态对产品面的影响（D4-A）

| 状态 | 公共目录/首页 | 店铺资料 | 买家聊天准入 | 员工/管理员登录 | 平台可见 |
| --- | --- | --- | --- | --- | --- |
| `DRAFT` | 不出现 | 404 | 拒绝 | 允许（首管理员先配置） | 可见/可启用 |
| `ACTIVE` | 出现 | 200 | 放行 | 允许 | 可见/可停用 |
| `DISABLED` | 不出现（≤5s） | 404 | 拒绝 | 允许（修复/导出） | 可见/可再启用 |

不做物理删除；`DISABLED → ACTIVE` 可逆。买家登录层不强制拦截（范围外）；业务入口在 `ChatAdmission`/店铺资料/目录收口。状态变更写租户审计 + 平台审计，actor 具名 `authenticated=true`。

### 3.7 审计（D1-B / D3-A）

| 动作常量 | 账本 | 触发 | actor | authenticated | objectId |
| --- | --- | --- | --- | --- | --- |
| `PLATFORM_OPERATOR_BOOTSTRAPPED` | platform | 一次性 bootstrap | 新 operator 用户名 | true | operatorId |
| `PLATFORM_LOGIN_SUCCEEDED` | platform | 平台登录成功 | operator 用户名 | true | operatorId |
| `PLATFORM_OPERATOR_STATUS_CHANGED` / `PLATFORM_OPERATOR_PASSWORD_CHANGED` | platform | 停用/启用/改密 | 操作 operator 用户名 | true | operatorId |
| `PLATFORM_TENANT_CREATED` / `PLATFORM_TENANT_ACTIVATED` / `PLATFORM_TENANT_DISABLED` | platform | 平台建店/启停 | operator 用户名 | true | tenantId |
| `TENANT_CREATED` / `TENANT_ACTIVATED` / `TENANT_DISABLED` | tenant | 同上（双写） | operator 用户名 | true | tenantId |
| `IDENTITY_ACCOUNT_CREATED` | tenant | 首管理员/坐席创建 | operator 或租户 ADMIN 用户名 | true | accountId |
| `IDENTITY_ACCOUNT_ACTIVATED` | tenant | 邀请码激活 | 账号 username | true（邀请码为服务端可校验凭证） | accountId |
| `IDENTITY_ACCOUNT_ACTIVATION_REISSUED` | tenant | 重发邀请码 | operator 或租户 ADMIN 用户名 | true | accountId |

- **平台账本**写 `platform_audit_event`（`platform_audit` 表无 `tenant_id`），通过 `GET /api/v1/support/platform/audit` 查；**租户账本**写既有 `audit_event`（`tenant_id NOT NULL` 不变），`AuditService` 增加 `publishForTenant(tenantId, ...)` 显式租户重载，既有 `publish` 行为不变。
- 网关在平台请求里把 `PlatformContext.username()` 放进 `X-Actor`、`X-Actor-Authenticated: true`；不传 ops token、不读 `X-Platform-Operator`（该头在 v1.0 不存在）。
- **禁止**把平台令牌、租户令牌、ops token、邀请码、口令/哈希写进审计 `detail`、日志、响应头；测试用 grep 断言。
- 所有审计事件都具名且 `authenticated=true`；`Actor.SYSTEM` 只允许用于无操作人的系统内部事件，本轮平台业务动作不使用。

### 3.8 前端入口（D1-B / D2-A / D3-A）

- **平台页 `/platform/`**：匿名静态入口 + 平台账号登录表单（operator 用户名 + 口令）；登录后可列店、建店、启停、重发邀请码、看平台审计；令牌只放内存；一次性邀请码只显示一次。
- **首页 `/`**：`fetch('/api/v1/support/store-catalog')` 动态渲染，错误态不显示硬编码卡。
- **调试台 `/console.html`**：保留员工/ops 读店铺列表，删 T001–T004 fallback。
- **工作台 `/workspace/`**：ADMIN 可见「员工」视图与激活入口；AGENT 不可见；`STAFF` 只在前端投影，不进 JWT。
- **构建产物**：`frontend-workspace` 重新 build，`static/workspace/**` 提交，CI 字节检查通过。

---

## 4. Allowed paths（精确到文件；实现轮只允许这些）

> 路径以仓库根为基准；`**` 只用于构建生成目录。未列出的主代码/测试/配置一律不许改。实现轮若确需新增测试文件，先在本契约追加路径。

### 4.1 契约 / tracker / ADR / 文档

- `plans/b15-sp-platform-onboarding.md`（本文件；实现轮在 §11 追加修订记录）
- `.scratch/shoppilot-mvp/issues/248-b15-sp-platform-onboarding.md`（新建票；核实当前最高 247）
- `.scratch/shoppilot-mvp/README.md`（frontier 状态）
- `docs/adr/0093-platform-onboarding-and-tenant-catalog.md`（新建；核实当前最高 0092；写明 D1–D4 与平台账号/令牌/审计口径，不改旧 ADR 原文）
- `docs/EVIDENCE.md`（登记证据与复跑命令，含 D2 可用性取舍）
- `docs/CODE_MAP.md`（平台账号/平台令牌/平台审计/租户目录/员工页落点）
- `docs/STATUS.md`（由脚本生成，不手改数字）
- `docs/TUNING_PLAN.md`（仅 `verify_doc_truth.py` 所需的 JVM 数字同步）
- `README.md`（仅数字/状态同步）
- `CONTEXT.md`（**只允许新增**「平台账号」「平台令牌」「一次性邀请码」「员工」「店铺目录」词条；不得改写既有定义）
- `RUNBOOK.md`（平台入口、bootstrap 流程、环境变量、平台令牌生命周期）
- `docs/PROJECT_PLAN.md`（仅当前方向/本轮状态同步）

### 4.2 共享契约（shoppilot-tool-api）

- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/PlatformOperatorView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/PlatformLoginRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/PlatformBootstrapRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/PlatformOperatorStatusRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantCreateRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantStatusRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/tenant/TenantCatalogEntry.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/PlatformAuditView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/AccountActivationRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/StaffAccountCreateRequest.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/StaffAccountView.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/identity/ActivationTicket.java`（新）
- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java`（只加常量，不改既有值）
- `shoppilot-tool-api/src/test/java/com/shoppilot/tool/PlatformOnboardingDtoTest.java`（新；DTO 覆盖率回归补测）

> **不改** `UserRole.java`：平台运营者是 `scope=PLATFORM` 的独立身份类型，不是第四个角色；员工仍是 `AGENT`，首管理员仍是 `ADMIN`。

### 4.3 biz-mock 主代码

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/PlatformOperator.java`（新，无 tenant_id）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/PlatformAuditEventRow.java`（新，无 tenant_id）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/Tenant.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/UserAccount.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/PlatformOperatorRepository.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/PlatformAuditEventRowRepository.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/TenantRepository.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/UserAccountRepository.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/seed/SeedRunner.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/seed/IdentitySeedRunner.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/PlatformOperatorService.java`（新；bootstrap/login/改密/启停/锁定）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/PlatformAuditService.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/TenantCatalogService.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/AccountActivationService.java`（新）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/TenantWriteService.java`（新；`@Transactional` 独立 bean，供门面在绑定租户上下文后调用，见 §11 v1.0.1）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/AccountActivationWriteService.java`（新；同上，激活/重发写事务 bean）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/IdentityService.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/tenant/ActorContext.java`（新；具名 actor 上下文，未知或未认证回退为 `Actor.SYSTEM`，平台审计据此拒绝）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/audit/AuditService.java`（只加显式租户重载）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/PlatformAuthController.java`（新：`/api/platform/auth/login`、`/api/platform-bootstrap`、`/api/platform/operators/me`、`/status`、`/password`、`/audit`）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/TenantAdminController.java`（新：`/api/admin/tenants/catalog` 及平台写内部端点）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/IdentityController.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/InternalAuthFilter.java`（只把 `/api/platform/` 加入 `platformScoped`，与 `/api/admin/` 同口径）

> `AdminController.java` 不改：既有 `GET /api/admin/tenants` 保持原样；新目录/租户写端点在 `TenantAdminController`。

### 4.4 biz-mock 双 Flyway 迁移（核实：两目录最新均 V15）

- `shoppilot-biz-mock/src/main/resources/db/migration/V16__platform_onboarding_and_tenant_catalog.sql`（新）
- `shoppilot-biz-mock/src/main/resources/db/migration-postgresql/V16__platform_onboarding_and_tenant_catalog.sql`（新）

> V15 已被 `knowledge_publish_state` 占用；只允许 V16。一个版本同时建 `platform_operators`、`platform_audit_event`、扩展 `tenants`/`users`；两目录同版本、同语义，`PostgresMigrationParityTest` 必须通过。

### 4.5 biz-mock 测试

- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformOperatorServiceTest.java`（新：bootstrap 一次性、BCrypt、锁定、启停、改密版本）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformAuditServiceTest.java`（新：平台账本具名 actor + authenticated=true、无 token/邀请码）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformAuthControllerTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/TenantCatalogServiceTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/TenantAdminControllerTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/AccountActivationServiceTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/IdentityAccountAdminTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/IdentitySeedIsolationTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/PlatformOnboardingIntegrationTest.java`（新）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/SchemaMigrationTest.java`（**只加断言**：新表/新列存在、既有断言不动）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/AuditTenantLifecycleTest.java`（新）

### 4.6 gateway 主代码（D1-B 重算）

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/PlatformContext.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/PlatformAuthController.java`（新：`/auth/platform-bootstrap`、`/auth/platform/login`）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/PlatformOperatorClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/JwtService.java`（**新增平台签发/验签分支**；既有 `verify` 签名与 tenant 行为不变，新增对 `scope=PLATFORM` 的显式拒绝）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AuthFilter.java`（按路径前缀二选一验签；平台分支写 `PlatformContext`，租户分支不变；只加精确静态放行）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/RequestTrace.java`（新增 `bindPlatform`/平台 MDC 键与清理）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformAuthInterceptor.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/config/WebMvcConfig.java`（注册平台拦截器到 `/api/v1/support/platform/**`）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/TenantCatalogClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/TenantAdminClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/tenant/PlatformAuditClient.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformTenantController.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/PlatformOperatorController.java`（新：me/status/password/audit 转发）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StoreCatalogController.java`（新）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StaticEntryController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/StoreProfileController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatAdmission.java`（保留 4 参兼容构造器，生产用 5 参）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/Capabilities.java`（加 `STAFF`）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/AccountController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/identity/IdentityClient.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/store/StoreProfileService.java`（保留既有构造器兼容重载）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/config/TenantDomainRegistry.java`（保留既有构造器兼容重载）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ratelimit/RateLimitService.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatController.java`（**只改**准入拒绝分支：`guard.catalogRejected()` → 503 + `tenant.catalog.unavailable`；SSE 拒绝分支先判 `catalogRejected()` 再取 `decision()`；限流 429 与正常问答路径不变）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChannelController.java`（同上，**只改**准入拒绝分支）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/WidgetController.java`（同上，**只改**准入拒绝分支）

> v1.0.5 补登：AC7 的目录拒绝 → 503 映射位于上述三控制器，v1.0 冻结清单漏登；除准入拒绝分支外不改任何行为。

> **不改** `UserRole.java`、`TenantContext.java`、`OpsAuthorizationInterceptor.java`、`OpsController.java`。平台身份走并行分支，既有租户令牌/角色/ops 语义与测试零改动。

### 4.7 gateway 测试（D1-B 重算）

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/PlatformContextTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/JwtServicePlatformTest.java`（新：平台签发/验签、无 tid、租户验签拒绝平台令牌、反之亦然）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/PlatformAuthControllerTest.java`（新：bootstrap 一次性、平台登录、锁定）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/AuthFilterPlatformTest.java`（新；既有 `AuthFilterTest` 不改）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformAuthInterceptorTest.java`（新：停用/改密后 401）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformTenantControllerTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformOperatorControllerTest.java`（新：审计/me/status/password）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/StoreCatalogControllerTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/AccountControllerActivationTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/AccountControllerStaffTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/ChatAdmissionTenantStatusTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/PlatformOnboardingHttpTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/tenant/TenantCatalogClientTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/store/StoreProfileServiceCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/config/TenantDomainRegistryCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ratelimit/RateLimitServiceCatalogTest.java`（新）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/identity/StaticEntryExemptionTest.java`（**只加** `/platform/`、`/platform/index.html`、公共目录断言；既有断言不动）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/IdentityArchitectureTest.java`（**只加**平台身份只经 `PlatformContext` 的 ArchUnit 断言；既有规则不动）

### 4.8 gateway 配置 / 静态资源 / 生成产物

- `shoppilot-gateway/src/main/resources/application.yml`（只加 `shoppilot.tenant-catalog.ttl-seconds: 5`、`shoppilot.platform.token-ttl: 15m`、`shoppilot.platform.operator-check-ttl-seconds: 5` 与注释；既有 `tenant-domains`/`store-profiles` 保留为 T001–T004 兼容回退）
- `shoppilot-gateway/src/main/resources/static/index.html`
- `shoppilot-gateway/src/main/resources/static/console.html`
- `shoppilot-gateway/src/main/resources/static/platform/index.html`（新；平台账号登录表单，不是 ops token 输入框）
- `shoppilot-gateway/src/main/resources/static/workspace/**`（前端 build 生成；提交）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅当买家端错误文案需改；否则不动）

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

### 4.11 明确不允许（即使看起来相关）

- `docs/contracts/**`（当前不存在；任务书点名的六个契约文件若出现也不得改）
- `knowledge/**`（文件语料）
- `.gitattributes`
- `docs/adr/0004-*`、`0029-*`、`0056-*`、`0086-*`（结论原文一字不动；只允许新增 0093）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsAuthorizationInterceptorTest.java`、`RoleGuardAndActorTest.java`、`identity/AuthFilterTest.java`（既有断言不动；平台测试另起文件）
- 退款状态机、`WriteClaimGuard`、gold、阈值、指标分母、`judge()`、覆盖率地板
- `docker-compose.yml`、`config/channels.json`、`shoppilot-gateway/src/main/java/com/shoppilot/gateway/channel/**`（SP-CH 独立）
- `pom.xml` / `package.json` 的生产依赖（不新增依赖；JWT 库已有，不引入新库）
- `.env`、密钥、真实令牌、邀请码、口令哈希、本机日志、崩溃日志、`target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/`
- 历史证据目录（`eval/results/` 既有目录、`loadtest/results/` 既有文件、`docs/` 既有报告）不得移动/重命名/删除
- 草案 D1-A 的任何实现：`X-Platform-Operator` 自报头、`authenticated=false` 的平台审计、ops token 用于平台业务写

---

## 5. Acceptance criteria（可判定，共 13 条）

> 每条都要求「代码/接口/数据/文档」至少一处可机器验证；演示脚本与 JVM 测试至少各覆盖一次。基线数字以 `docs/STATUS.md` 与冻结时 `mvnw verify` 为准；实现后只增不减。

**AC1 — 平台账号、平台令牌与权限边界（D1-B）**
- `POST /auth/platform-bootstrap`：表为空且 `X-Ops-Token` 有效 → 201 并创建具名 operator；表非空 → 409；ops token 缺失/错误 → 401/403。响应与审计不含口令/哈希/token。
- `POST /auth/platform/login`：正确 operator + 口令 → 200，响应含平台令牌（`scope=PLATFORM`、无 `tid`/`cid`）；错误口令 → 401；5 次失败 → 429 + `Retry-After`；停用账号 → 401。
- 平台令牌调 `/api/v1/support/platform/**` → 200；租户 ADMIN/AGENT/BUYER JWT 调同一端点 → 401；`X-Ops-Token`（bootstrap 之后）调平台业务端点 → 401/403；平台令牌调 `/api/v1/support/ops/**` 与租户聊天路径 → 401。
- 停用 operator 或改密（`pv` 变化）后，旧平台令牌在 ≤5 秒内被拒；过期令牌被拒；不存在 `X-Platform-Operator` 自报头。
- 既有 `GET /api/v1/support/ops/tenants` 的「店铺 ADMIN 200 / 坐席 403 / ops token 200」原样通过，既有测试零改动。

**AC2 — 建店事务、重复 409、零文件写入**
- 合法平台请求 → 201；响应含 `tenantId`、`status=DRAFT`、`adminUsername`、一次性邀请码与 `expiresAt`；明文码只出现一次。
- 重复 `tenantId` → 409 `tenant.exists`；非法 ID/域名/配额/空名称 → 400；错误信封与 `ApiError` 口径一致。
- 注入事务失败（测试 seam）→ 租户/账号/邀请列/双审计全部回滚；502，不返回半成品。
- 写操作后 `git status --short` 不出现 gateway `application.yml`、`config/scenarios/*`、`static/**` 变动（证明只写 DB）。

**AC3 — 首管理员邀请码、弱口令 400、冷启动（D3-A）**
- 建店后 DB `activation_token_hash` 不等于明文码；日志/审计/响应头无明文码；`pending_activation=true`。
- `/auth/activate`：长度 <8、等于用户名/租户号、命中静态拒绝表 → 400，码不消费；正确码 + 合格口令 → 200；`pending_activation=false`、`activation_used_at` 非空、hash 清空。
- `/auth/login` 成功，租户 JWT `role=ADMIN`、`tid` 正确；`/auth/me` 能力含 `STAFF`/`TENANTS`。
- 同码再用 → 409/410；过期码 → 410；错码 → 400/401；未知租户/用户名 → 不泄露存在性的统一错误；重发码后旧码立即失效。
- **冷启动**：激活后重启 gateway + biz-mock（或新上下文）原口令仍可登录；不依赖 `IdentitySeedRunner`；设置演示口令时平台新租户不会出现共享 buyer/agent/admin 账号。

**AC4 — 无需重启即时可见**
- 建店并启用后不重启网关：同实例下一次公共目录即含该店；首页刷新出现卡片；店铺资料返回 DB 值；限流读到新配额。
- 跨实例 ≤5 秒可见；超时不可见视为失败；TTL 边界写入文档。
- 公共目录只含 `ACTIVE`，字段不含配额/guarantees/账号；T001–T004 仍可见，首页不再硬编码。

**AC5 — 停用/未发布店铺不出现（D2-A）**
- `DRAFT`：公共目录/首页无、店铺资料 404、买家聊天拒绝、不建会话/工单；平台列表可见可启用。
- `ACTIVE → DISABLED`：≤5 秒内公共目录消失、首页无卡、资料 404、聊天拒绝；`DISABLED → ACTIVE` 恢复。
- `static/index.html`/`console.html` 无 T001–T004 硬编码渲染（grep 断言）；既有 T001–T004 ACTIVE 时仍正常出现。

**AC6 — 员工列表与建坐席（跨租户隔离）**
- 租户 ADMIN `GET /auth/accounts` → 200，仅本租户 AGENT/ADMIN；无哈希/邀请码。
- `POST /auth/accounts` 只建 AGENT → 201 + 邀请码；新坐席激活/登录成功；`/auth/me` 为 `AGENT` 且无 `STAFF`/`TENANTS`；侧栏无员工入口。
- AGENT/BUYER 调员工端点 → 403；租户 ADMIN 建 ADMIN → 400/403。
- T001 ADMIN 看不到 T002 员工；直查 T002 accountId → 404（`@TenantId` 隔离）。

**AC7 — biz-mock 不可达 fail-closed（owner D2 裁决已接受）**
- 停 biz-mock 或 seam：平台建店/改状态/重发 → 502 `downstream.unreachable`，DB 零新增，不写本地文件/缓存。
- 公共目录 → 502；首页错误态（无硬编码卡）；店铺资料 → 502；新买家聊天 → **503 `tenant.catalog.unavailable`**（owner D2 明确接受的可用性取舍），不建会话/工单；平台审计/列表 → 502。
- 恢复后下一次请求成功；无超 TTL 负缓存；默认 QPS 回退被记录为降载例外，不被当成 ACTIVE 证据。

**AC8 — 双迁移 / 单写源一致（编号已核实）**
- H2/PG 都恰好新增 `V16__platform_onboarding_and_tenant_catalog.sql`，版本集合一致；`PostgresMigrationParityTest` 过；`SchemaMigrationTest` 既有断言不动、新增表/列断言过；`ddl-auto=validate` 仍 true。
- T001–T004 回填 `status=ACTIVE`（T004 `domain=HOTEL`）；新租户 `DRAFT`；既有 `users.pending_activation=false`；`platform_operators`/`platform_audit_event` 无 `tenant_id`。
- DB 优先于静态副本：测试中改 DB 名称，生产接线返回 DB 值；既有构造器仍返回 yml 资料，既有测试不改断言。
- 建店事务只写 DB 五处（tenants/users/激活列/租户审计/平台审计）；`git status` 证明。

**AC9 — 审计具名且 authenticated=true；双账本隔离**
- 建店/启停/账号创建/激活/重发/平台登录/平台账号启停改密都落审计；`actor` 为具名 username，`actor_authenticated=true`，`objectId`/`detail` 完整。
- 平台动作写 `platform_audit_event`，租户内动作写 `audit_event`（`tenant_id` 非空不变）；跨租户租户审计查不到；平台审计经平台令牌可读。
- 审计/日志/响应头无平台令牌、ops token、邀请码、口令、口令哈希（grep 断言）。
- `AuditService.publish` 既有行为不变；`publishForTenant` 不破坏租户隔离；`Actor.SYSTEM` 不用于本轮平台业务动作。

**AC10 — 前端与静态入口**
- `/platform/` 匿名可加载，平台账号登录表单可用；不用 ops token；令牌只放内存；可建店/启停/看邀请码/看平台审计。
- 首页动态目录、错误态无硬编码卡；console 无 fallback；工作台员工视图/激活页可用；ADMIN 可见员工，AGENT 不可见。
- `npm ci && npm run typecheck && npm test && npm run build` 在 `frontend-workspace` 全绿；`static/workspace/**` 重新生成并提交；无未跟踪产物。
- `StaticEntryExemptionTest` 新增 `/platform/`、`/platform/index.html`、公共目录断言通过；既有断言不动；`/admin/tenants` 仍不误放行。

**AC11 — 回归与禁面**
- `.\mvnw.cmd -B -ntp verify` 退出 0；tests > 967、suites ≥ 163、0 failures/errors/skipped（冻结基线只增不减）。
- `git diff` 不含退款状态机、`WriteClaimGuard`、gold、阈值、`judge()`、覆盖率地板、`docs/contracts`、`knowledge/**`、`.gitattributes`。
- 既有测试断言零改动：`OpsAuthorizationInterceptorTest`、`RoleGuardAndActorTest`、`AuthFilterTest`、`StoreProfileServiceTest`、`TenantDomainRegistryTest`；`StaticEntryExemptionTest`/`SchemaMigrationTest`/`IdentityArchitectureTest` 只加断言；新增测试均在 §4 清单内。
- `pom.xml`/`package.json` 无新增生产依赖；无手工 SQL；无 `.env`/密钥/令牌提交；无历史证据移动。

**AC12 — 3 分钟演示脚本**
- `pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1` 退出 0；3 分钟内完成 §9；输出 `eval/results/platform-onboarding-<stamp>/summary.json`、`report.md`、`commands.log`。
- 脚本不写死口令/令牌；从环境变量读取 bootstrap ops token 与平台账号口令；缺变量 exit 2 并点名变量；邀请码只在脚本变量中流转，不写日志。
- 证据登记 `docs/EVIDENCE.md`；脚本可重复运行（唯一租户号 / 409 失败路径）；不依赖手工 SQL 清理。

**AC13 — 平台账号生命周期与具名审计（D1-B 专项）**
- Bootstrap 只在账号表为空时成功；第二次返回 409；平台口令策略（长度≥8、BCrypt、失败锁定 5/15、改密递增 `pv`、停用后令牌 ≤5 秒失效），无默认/共享口令。
- `platform_audit_event` 与 `audit_event` 的 actor 一致且 `authenticated=true`；`X-Actor-Authenticated: false` 不出现在平台写请求转发链（代码断言）。
- 平台令牌 JWT 不含 `tid`/`cid`，租户令牌不含 `scope=PLATFORM`；两类令牌不可互换（签名仍用既有密钥，不新增依赖）。
- 无 `X-Platform-Operator`、无 ops token 进入平台业务请求；`UserRole` 枚举仍只有三项。

---

## 6. Verification commands

> 全部在仓库根执行（Windows PowerShell 7；Linux/CI 用 `bash ./mvnw` 等价）。每条记录完整输出与退出码；Verifier 必须亲跑，实现方自评不算证据。

### 6.1 基线与工作区

```powershell
git rev-parse HEAD
git status --short
git diff --check
```

期望：HEAD 记录进证据；`git status --short` 只出现 §4 清单内改动；`git diff --check` 无输出。

### 6.2 全量 JVM

```powershell
.\mvnw.cmd -B -ntp verify
```

期望：exit 0；tests > 967、suites ≥ 163、0 failures / 0 errors / 0 skipped（以冻结时 STATUS 为基线，只增不减）。

### 6.3 定向测试（D1-B 重算）

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test "-Dtest=PlatformOperatorServiceTest,PlatformAuditServiceTest,PlatformAuthControllerTest,TenantCatalogServiceTest,TenantAdminControllerTest,AccountActivationServiceTest,IdentityAccountAdminTest,IdentitySeedIsolationTest,PlatformOnboardingIntegrationTest,AuditTenantLifecycleTest" "-Dsurefire.failIfNoSpecifiedTests=false"

.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test "-Dtest=PlatformContextTest,JwtServicePlatformTest,PlatformAuthControllerTest,AuthFilterPlatformTest,PlatformAuthInterceptorTest,PlatformTenantControllerTest,PlatformOperatorControllerTest,StoreCatalogControllerTest,AccountControllerActivationTest,AccountControllerStaffTest,ChatAdmissionTenantStatusTest,PlatformOnboardingHttpTest,TenantCatalogClientTest,StoreProfileServiceCatalogTest,TenantDomainRegistryCatalogTest,RateLimitServiceCatalogTest,StaticEntryExemptionTest,IdentityArchitectureTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

期望：exit 0；0 failures/errors/skipped。`-Dsurefire.failIfNoSpecifiedTests=false` 只用于避免根 reactor 无同名类误报，不得掩盖真实失败。

### 6.4 文档真值 / 链接 / 覆盖率

```powershell
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_coverage.py
python scripts/check_doc_links.py
python scripts/verify_onepager.py
```

期望：全部 exit 0；数字由脚本重算，禁止手改分母；脚本不存在时记录并说明，不得跳过不记。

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

期望：全绿；`static/workspace/**` 重新生成并提交；`git status` 无未跟踪产物。

### 6.6 PowerShell 语法

```powershell
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
```

期望：exit 0。

### 6.7 演示脚本（栈已起）

```powershell
pwsh -NoProfile -File scripts/verify-platform-onboarding.ps1
```

期望：exit 0；3 分钟内完成 §9；证据落到 `eval/results/platform-onboarding-<stamp>/`；失败路径必须实际执行或显式 skip 并标注，不得假装跑过。

### 6.8 卫生

```powershell
git diff --check
git status --short
```

期望：`git diff --check` 无输出；`git status --short` 只出现 §4 允许路径；无 `.env`、密钥、日志、崩溃日志、`target/`、历史证据改动。

---

## 7. Forbidden（任一发生即验收失败）

1. **不改/删/弱化既有断言换通过**；`OpsAuthorizationInterceptorTest`、`RoleGuardAndActorTest`、`AuthFilterTest`、`StoreProfileServiceTest`、`TenantDomainRegistryTest` 零改动；`StaticEntryExemptionTest`/`SchemaMigrationTest`/`IdentityArchitectureTest` 只加断言。
2. **不碰退款状态机、`WriteClaimGuard`、gold、阈值、分母、`judge()`、覆盖率地板**。
3. **不新增生产依赖**（Maven/npm）；JWT 库既有，不引入身份框架、邮件或新前端框架。
4. **不手工 SQL**；演示清理不得用 SQL。
5. **不写死默认口令/共享口令**；平台新建租户不得获得 `IdentitySeedRunner` 演示账号；契约/代码/演示脚本不得含示例口令。
6. **不提交 `.env`、密钥、真实令牌、邀请码、口令哈希、本机日志、崩溃日志**；平台令牌与邀请码只放内存/一次性变量；禁止进审计 `detail`、日志、响应头。
7. **不改 `docs/contracts` 六文件**（当前不存在）、`knowledge/**`、`.gitattributes`。
8. **不改 ADR 0004 / 0029 / 0056 / 0086 原文**；只新增 0093。
9. **不实现草案 D1-A**：禁止 `X-Platform-Operator` 自报头、禁止平台审计 `authenticated=false`、禁止 bootstrap 之后用 ops token 做平台业务写、禁止把平台写成租户或第四个角色。
10. **不把平台写端点挂在 `/ops/tenants` 下**，不改既有 GET 行为；平台业务写只在 `/api/v1/support/platform/**`。
11. **不做 SP-CH**；它是独立可选项，需另开票/扩契约。
12. **不移动/重命名/删除历史证据目录**；不清理 `target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/`。
13. **本轮不改产品代码、不 push、不开 PR**；只提交本契约文件。

---

## 8. 风险与边界

### R1 — 三处写源收敛后的传播
目录 5s TTL 内多实例短暂不一致；静态副本仍作 T001–T004 回退，未来可能漂移；三个读取点漏改一个会不同步。缓解：统一 `TenantCatalogClient`、写后本实例失效、启动一致性校验、AC4/AC8。

### R2 — 双 Flyway 与既有数据
H2/PG 语法差异；`not null default` 在 PG 大表回填；V16 同时建平台表与租户列，回滚粒度变大；`SchemaMigrationTest` 只测 H2。缓解：两目录同 V16、默认值回填、`PostgresMigrationParityTest`，PG 不可用则记录边界不假装通过。

### R3 — 平台身份分轨的回归面（D1-B 新增）
改 `JwtService`/`AuthFilter` 是认证核心，既有 19 处租户令牌测试必须零改动通过；两类令牌若被交叉接受就是越权。缓解：并行 `verifyPlatform`/`PlatformContext`，路径前缀二选一验签，`JwtServicePlatformTest`/`AuthFilterPlatformTest`/`IdentityArchitectureTest` 断言不可互换；`UserRole` 零改动。

### R4 — 审计双账本的一致性
`audit_event.tenant_id NOT NULL` 不变；平台账本与租户账本要双写且 actor 一致；平台作用域直接调 `publish` 会缺租户抛错。缓解：`publishForTenant` 显式租户 + `PlatformAuditService` 平台账本；AC9 双账本断言；平台审计大屏 UI 不在本轮。

### R5 — seed 给平台新租户塞演示账号
当前 seed 遍历所有租户，只看 `buyer` 是否存在；设置演示口令后重启会给平台新租户塞共享口令账号，破坏首管理员与审计。缓解：白名单 T001–T003、`IdentitySeedIsolationTest`、AC3，不能只写文档。

### R6 — fail-closed 的可用性代价（owner D2 已接受）
biz-mock 抖动会让首页/资料 502、新买家会话 503；默认 QPS 回退容易被误读为 fail-open。缓解：§3.3 矩阵标注「owner D2 已接受」；AC7 区分写/读/准入/限流；EVIDENCE 记录读数与限制；实现轮不得自行改回静态回退。

### R7 — 邀请码丢失/泄露
明文只显示一次，没有邮件投递；丢了靠重发；屏幕/剪贴板泄露面。缓解：重发端点 + 旧码立即失效、哈希存储、日志/审计 grep、TTL 7 天、演示脚本不写日志。

### R8 — 演示可重复性与持久化
H2 重启清空、PG 持久化；固定 T005 第二次 409；无删除接口且禁手工 SQL。缓解：唯一租户号、409 作为失败路径演示、不依赖 `/api/admin/demo/reset`（不清租户）。

### R9 — 静态入口与构建陷阱
`/platform/` 或公共目录只加控制器不加 `AuthFilter` 放行 → 401；`StaticEntryExemptionTest` 既有断言改动违约；前端产物不提交 → CI 字节检查失败。缓解：三处同时改、只加断言、`npm run build` 后提交 `static/workspace/**`。

### R10 — 场景包优先级与 DB 优先
pack > yml 若继续压在 DB 上会覆盖平台新建租户；pack 内重复租户拒启。缓解：DB 优先、pack 只对 DB 无记录的旧租户生效、启动一致性校验、两个 Catalog 测试。

### R11 — 限流缓存与平台账号状态缓存
旧 60s 配额缓存与新 5s 目录不一致；平台 operator 状态/pv 的 5s 缓存让停用不是瞬时。缓解：统一 5s、写后失效、明确 TTL 边界写入 EVIDENCE；AC1/AC4。

### R12 — 范围蔓延
平台 refresh/自助注册、平台审计大屏、多店铺、SP-CH、真实邮件下发、租户删除，任何一项顺手做进来都会让 15-A1 失控。缓解：§1.2 + §4 精确路径 + §7 禁面。

### R13 — 平台账号 bootstrap 与令牌生命周期
bootstrap 用 ops token 创建首个具名账号；若 ops 配置关闭则无法 bootstrap；无 refresh 意味着 15 分钟后需重新登录；operator 停用后旧令牌最多 5 秒仍可用。缓解：RUNBOOK 写明 bootstrap 前置、AC1/AC13 精确断言、§10.4 列为仍需拍板的执行细节。

---

## 9. 3 分钟演示脚本

> 文件：`scripts/verify-platform-onboarding.ps1`。正常 + 失败路径全部机器可读；脚本不写死任何口令/令牌。

### 9.1 前置（0:00–0:20）
- 栈已起；环境变量：bootstrap ops token、平台 operator 用户名与口令、内部 token、base URL。
- 选唯一租户号（`T` + 时间戳后 4–6 位）；记录基线 HEAD/目录读数/卡片数。
- 缺变量或栈不可达 → exit 2 并点名变量，不假装跑过。

### 9.2 正常链路（0:20–2:10）
1. **（0:20–0:35）平台账号 bootstrap + 登录**：表为空时用 ops token 调 `/auth/platform-bootstrap` 创建具名 operator；第二次 409；`/auth/platform/login` 拿平台令牌（断言无 `tid`）。打印 actor 与令牌形状，不打印口令/令牌本体。
2. **（0:35–0:50）身份边界**：租户 ADMIN JWT 调平台建店 → 401；ops token 调平台业务写 → 401/403；平台令牌调租户 ops 路径 → 401。
3. **（0:50–1:10）建店**：建 `T00x`（DRAFT）+ 首管理员；断言 201、一次性邀请码、公共目录不含该店；重复 ID → 409。
4. **（1:10–1:30）邀请码激活/登录**：弱口令 → 400；正确码设密 → 200；`/auth/login` → 200；`/auth/me` 显示 `ADMIN`/`STAFF`/`TENANTS`；打开员工页。
5. **（1:30–1:50）启用与即时可见**：平台令牌改 `ACTIVE`，不重启刷新首页出现卡片；公共目录含该店；店铺资料返回 DB 名称；记录同实例可见耗时。
6. **（1:50–2:10）建坐席**：员工页建 AGENT → 201 + 邀请码；坐席激活/登录；`/auth/me` 为 `AGENT` 且无 `STAFF`；AGENT 调员工列表 → 403。

### 9.3 失败 / 降级路径（2:10–2:50）
7. **（2:10–2:25）停用**：改 `DISABLED`，≤5 秒首页/目录/资料/聊天按矩阵拒绝；再启用恢复。
8. **（2:25–2:40）biz-mock 不可达**：停 biz-mock 或 seam；平台建店 → 502 零副作用；公共目录 → 502 且首页无硬编码卡；新买家聊天 → **503**（owner D2 已接受的取舍）；恢复后下一次成功。
9. **（2:40–2:50）双账本审计**：平台令牌读 `/platform/audit` 打印 `PLATFORM_TENANT_CREATED` 等；内部 token + 目标租户读 `/api/audit` 打印 `TENANT_CREATED`/`IDENTITY_ACCOUNT_ACTIVATED`；断言所有 actor 具名、`authenticated=true`、detail 无码/口令/令牌。

### 9.4 证据输出（2:50–3:00）
- `eval/results/platform-onboarding-<stamp>/summary.json`：`tenantId`、状态码、可见耗时、审计事件、失败路径结果。
- `report.md` + `commands.log`；登记 `docs/EVIDENCE.md`；Verifier 在 `eval/results/platform-onboarding-verify-<stamp>/verdict.md` 独立裁定。

### 9.5 演示边界（必须写进报告）
- 单实例 + 本机栈；多实例只声明 ≤TTL。
- 平台令牌无 refresh（15 分钟过期重登）；真实邮件/短信投递、平台账号自助注册/审计大屏、多店铺、SP-CH、租户删除不在本轮。
- 唯一租户号、不手工 SQL 清理；失败路径无法执行时显式 skip，不得写成 pass。

---

## 10. 已裁决项的确认与仍需协调方拍板的执行细节

D1–D4 不再拍板；以下只是**实现层执行细节**，不改变裁决口径：

1. **平台令牌无 refresh**：本契约选 15 分钟 access + 过期重登（避免把 refresh 体系平台租户化）。若 owner 要求平台操作员长时间免登，需要另开「平台 refresh 令牌族」票，不在 15-A1。
2. **operator 状态/pv 校验 TTL 5 秒**：停用/改密后旧令牌最多 5 秒仍可用；若要求即时吊销需要每次请求查库（性能代价），请协调方确认 5 秒可接受。
3. **bootstrap 后的 ops token**：ops token 仅用于建首个 operator；既有 `/ops/**` 的运维用途不变。是否需要在 bootstrap 后自动关闭 ops 配置，请协调方确认（默认不关闭，避免破坏既有验收脚本）。
4. **平台审计保留期与查询过滤**：本轮提供 `GET /platform/audit` 基础查询，不做大屏/导出；保留期沿用 `audit_event` 现状，不新增配置。
5. **邀请码 TTL 7 天**：若 owner 要求更短，只改常量与 AC3 断言，不改方案。
6. **编号已核实**：ADR 0093、票 248、迁移 V16；无需再确认编号本身。

---

## 11. 契约修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-14 | 草案 v0.1 | 只读勘察；复核 B14 四条 caveat；D1–D4 候选/推荐（待裁决）；AC1–AC12；§1–§9 | 任务书；HEAD `0d9790c` 实测 |
| 2026-12-14 | **v1.0（冻结）** | 按 owner 书面裁决收敛：D1 改为**平台账号/平台令牌/平台审计 authenticated=true**（否决 D1-A，禁止 `X-Platform-Operator` 自报），D2/D3/D4 按 D2-A/D3-A/D4-A 冻结；确认「一次性邀请」= 一次性邀请码；§3.3 fail-closed 矩阵标注 owner D2 已接受 503/502；新增 `platform_operators`/`platform_audit_event`、V16 双迁移、平台登录/分轨验签/生命周期、ADR 0093/票 248 编号核实；§4/§6/§7 按 D1-B 重算；AC 增至 **13**；§10 由「待裁决问题」改为「执行细节」 | owner 2026-12-14 裁决（item 202 / `e3186`）；HEAD `fcab2f3` 实测；ADR/tracker/迁移编号核实 |
| 2026-12-14 | v1.0.1（实现轮路径补登） | §4.3 追加 `service/TenantWriteService.java`（新）与 `service/AccountActivationWriteService.java`（新）；二者把 `@Transactional` 拆到独立 bean，让调用方在事务开启前绑定目标租户的 Hibernate 会话。原因：Hibernate `CurrentTenantIdentifierResolver` 在事务开启时固定 session tenant，在事务方法体内 `TenantContextHolder.set(targetTenant)` 已太晚，`@TenantId` 行会误写 PLATFORM 会话并抛 `assigned tenant id differs from current tenant id`。影响：仅新增两个内部落笔 bean；§4.3 原有 `TenantCatalogService` / `AccountActivationService` 改为非事务门面，对外 API、AC、审计口径与 fail-closed 矩阵均不变。 | 实现轮实测：`TenantCatalogServiceTest` / `AccountActivationServiceTest` 在拆分前 7 个 DataIntegrityViolation；拆分后全绿。 |
| 2026-12-14 | v1.0.2（文档门禁路径补登） | §4.1 追加 `docs/TUNING_PLAN.md`（仅同步 `verify_doc_truth.py` 校验的两处 JVM 读数）；§6.4 的 `verify_doc_truth.py` 对该文件有硬锚点，不加路径就无法在实现轮做到全绿。原因：README / STATUS 已同步 1078/189，但 TUNING_PLAN 仍写 967/163，门禁红。影响：只改数字，不改判据、阈值、分母或历史归因。 | `scripts/verify_doc_truth.py` 实测；契约 §6.4 要求文档门禁 exit 0。 |
| 2026-12-14 | v1.0.3（新增文件登记补漏） | §4.3 追加 `tenant/ActorContext.java`（新），§4.2 追加 `src/test/java/com/shoppilot/tool/PlatformOnboardingDtoTest.java`（新）。原因：独立 Verifier 核对 `git diff origin/main...HEAD --name-status` 发现两文件已实现但 §4 清单与修订记录均未出现（121 路径中 119 命中）。影响：仅路径登记；不改变 AC、判据、阈值、分母或任何语义。 | Verifier verdict §路径合规；两文件已在 HEAD 实现并经 §6.2/§6.4 全绿。 |
| 2026-12-14 | v1.0.4（登记正文同步） | 在 §4.3 正文补登 v1.0.1 修订行声称已追加、但正文实际遗漏的 `service/TenantWriteService.java` 与 `service/AccountActivationWriteService.java`。原因：v1.0.1 修订行与 §4.3 正文不一致，Verifier 判为登记不完整。影响：仅同步登记正文；无语义、AC、判据、阈值或分母变化。 | Verifier verdict §路径合规；HEAD 已含两文件，§6.2/§6.3 全绿。 |
| 2026-12-14 | v1.0.5（fail-closed 映射路径补登） | §4.6 追加 `web/ChatController.java`、`web/ChannelController.java`、`web/WidgetController.java`，三处**只改** `guard.catalogRejected()` 拒绝分支：`tenant.catalog.unavailable` → 503 + 该错误码；`ChatController.stream` 先判 `catalogRejected()` 防 `decision==null` NPE；`tenant.not_active` 维持既有 429 拒绝口径（AC7 未冻结其状态码）。§4.7 不新增路径：503 HTTP 断言写进既有新测 `ChatAdmissionTenantStatusTest` / `PlatformOnboardingHttpTest`。原因：第二轮独立 Verifier 判 AC7 FAIL——停 biz-mock 后 `/chat` 实测 429 空体，未返回 §3.3/AC7 冻结的 `503 tenant.catalog.unavailable`，SSE 分支另有 NPE；而 429→503 的映射正位于上述三控制器，属 v1.0 冻结清单漏登，不是口径变更。影响：仅路径登记与 AC7 原文落实；AC、判据、阈值、分母、fail-closed 矩阵与其它语义不变。 | Verifier verdict `eval/results/platform-onboarding-verify-20261214-134941/verdict.md`；HEAD `1613aff` 实测。 |
> 冻结后任何口径/路径/AC 变更都必须追加一行，写明原因与影响；不得静默改写。本轮只提交本文件，不实现产品代码、不 push、不开 PR。

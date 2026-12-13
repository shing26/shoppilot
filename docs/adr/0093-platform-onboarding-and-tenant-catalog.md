# ADR 0093：平台入驻、租户目录单写源与一次性邀请码

Date: 2026-12-14　Status: **Accepted**（所有者 2026-12-14 书面裁决，item 202 / `e3186`；按 ADR 0033 先例的所有者政策覆盖 v1.0.0 冻结）

Owner basis: 所有者书面裁决 D1–D4。**不改** ADR 0004 / 0029 / 0056 / 0086 的结论原文。

Contract: [plans/b15-sp-platform-onboarding.md](../../plans/b15-sp-platform-onboarding.md)（v1.0 冻结）。
Ticket: [248-b15-sp-platform-onboarding](../../.scratch/shoppilot-mvp/issues/248-b15-sp-platform-onboarding.md)。

## Context

现有入驻链路依赖 ops token + `IdentitySeedRunner` 的固定演示账号；店铺目录散落在 gateway
`application.yml`（`tenant-domains` / `store-profiles`）与静态首页卡片里，新增店铺必须改配置、重启、改静态文件。
这与「租户目录只有一个写源」「平台不是租户」「仓库无默认口令」三条既有结论冲突。

## Decision

1. **D1 — 平台账号、平台令牌、平台审计（具名）**：平台运营者是独立账号，存 `platform_operators`，
   无 `tenant_id`；一次性 bootstrap 凭既有 `X-Ops-Token` 创建首个账号，口令由调用方提供（BCrypt 存储，
   不写契约/日志/审计）。平台令牌是独立 JWT（`scope=PLATFORM`、`sub`/`usr`/`pv`，无 `tid`/`cid`），
   与租户令牌在 `JwtService.verify` / `verifyPlatform` 两侧显式互斥。平台业务动作由
   `PlatformContext.username()` 署名，经 `X-Actor-Authenticated: true` 传入 biz-mock，平台审计
   `actor_authenticated=true`。**否决** `X-Platform-Operator` 自报头 + ops token 直接写业务（草案 D1-A）。
2. **D2 — 租户目录唯一写源 + fail-closed**：biz-mock `tenants` 表是目录、行业域、状态、配额的唯一写源。
   网关 5s 缓存，写后本实例失效，跨实例 ≤5s 传播。目录不可达时：写 502、公共目录 502、店铺资料 502、
   新买家会话 503 `tenant.catalog.unavailable`；限流默认 QPS 回退作为已记录的负载卸载例外。
   不回退到静态 fail-open。平台建店在一个事务里写 tenants / 首 ADMIN / 激活列 / 租户审计 / 平台审计，
   任一失败全回滚。
3. **D3 — 一次性邀请码 + 员工列表**：建店不生成可登录的初始口令，给首管理员挂服务端签发的
   32 字节 CSPRNG Base64URL 邀请码（库里只存 SHA-256，TTL 7 天，单次使用）。邀请码只让持有人
   设置自己的口令，不是初始口令、不是共享口令、不走找回口令流程。租户 ADMIN 可列员工、建 AGENT、
   重发邀请码（旧码立即失效）。
4. **D4 — 租户=业务主体，平台不作租户**：`domain`（ECOMMERCE / HOTEL）区分行业，平台账号表与平台审计表
   都没有 `tenant_id`；不新增 `shop` 实体，不引入第二个隔离单位，不改写 ADR 0004 / `CONTEXT.md` 的租户定义。

## Consequences

- 新增店铺不再改配置/静态文件；5s TTL 是可见性上限，写后本实例立即失效。
- biz-mock 抖动会让首页/资料 502、新买家会话 503；这是 owner 已接受的可用性取舍（见 `docs/EVIDENCE.md`）。
- operator 停用/改密后旧平台令牌最多 5s 仍可用（状态/pv 检查缓存）；15 分钟令牌无 refresh。
- V16 双 Flyway 迁移同时建 `platform_operators` / `platform_audit_event` 并扩展 `tenants` / `users`。

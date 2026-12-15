# ADR 0094：平台控制台——平台审计查询页与租户生命周期 UI

Date: 2026-12-15　Status: **Accepted**（所有者 2026-12-15 书面裁决，item 207 / `e3333`、`e3346`；按 ADR 0033 先例的所有者政策覆盖 v1.0.0 冻结）

Owner basis: 所有者书面裁决 D10-1=A、D10-2=A、D10-3=A、D10-4=A、D10-5=A（全取推荐）。**不改** ADR 0004 / 0029 / 0056 / 0086 / 0092 / 0093 的结论原文；本 ADR 只新增，记录政策依据与边界。

Contract: [plans/b17-sp-audit-tenant.md](../../plans/b17-sp-audit-tenant.md)（v1.0 冻结）。
Ticket: [249-b17-sp-audit-tenant-console](../../.scratch/shoppilot-mvp/issues/249-b17-sp-audit-tenant-console.md)。
Related: [ADR 0093](0093-platform-onboarding-and-tenant-catalog.md)（平台身份、租户目录与一次性邀请码）。

## Context

B15-SP / ADR 0093 交付了平台身份、平台令牌、租户目录单写源与建店/启停/重发邀请码的后端端点，但 `/platform/`
实际只是一个 88 行的平台账号登录表单：登录后令牌放进闭包即结束，没有租户列表、建店、启停或审计查询 UI。
B15 契约 §3.8 / AC10 曾承诺平台页可「列店、建店、启停、重发邀请码、看平台审计」，同时 §1 又将平台级审计大屏 UI
列为范围外。因此 SP-5（平台审计查询页）既可能是 AC10 缺口闭合，也带有冻结期新功能面的性质；SP-6（租户生命周期 UI）
则是已承诺产品面的直接补齐。

平台账本 `platform_audit_event` 与租户账本 `audit_event` 分离，平台账本无 `tenant_id`；现有查询只能按 `action`
或 `operator` 二选一，且没有 `objectId`。平台页是匿名静态入口，授权边界仍在 API（`Authorization: Bearer` 平台令牌）。

## Decision

1. **D10-1 — 政策依据**：按 ADR 0033 先例由所有者书面政策覆盖 v1.0.0 冻结线，登记本 ADR 0094；SP-5/SP-6 定位为
   B15 AC10 产品面补齐，同时承认 SP-5 曾被 B15 列为范围外，不把其伪装成纯缺口修复。不新建平台角色、不改租户状态机后端语义。
2. **D10-2 — 审计查询**：`GET /api/v1/support/platform/audit` 支持 `action`、`operator`、`objectId`、`limit`
   的 AND 组合，空值忽略，`limit` 仍夹在 1..200，按 `occurredAt` 倒序。只改查询路径（repository/service/controller/client
   的窄参数扩展），不新增表、索引、迁移、时间范围或分页。
3. **D10-3 — SP-6 边界**：租户生命周期只做 list / create / activate / disable；**不做**重发邀请码。重发缺少平台按租户列账号的
   端点，且当前重发只写租户账本、不写平台账本，应另开票设计。
4. **D10-4 — 页面架构**：无构建静态 ES module（`static/platform/index.html` + `app.js` + `platform.css`）；
   不新增依赖、npm 工程或前端框架。平台令牌只保存在模块闭包内存，不写 storage/Cookie/URL；一次性邀请码只在创建响应后的
   当前 DOM/内存中出现，关闭即清除。
5. **D10-5 — 状态转换**：租户状态只在前端约束（DRAFT→ACTIVE、ACTIVE→DISABLED、DISABLED→ACTIVE，停用需二次确认）；
   后端 `TenantWriteService` 保持 B15 语义不变。

## Considered Options

- **D10-1**：只按 B15 AC10 缺口修复、不建 ADR：否决。SP-5 与 B15「审计大屏 UI 不在本轮」原文存在解释张力，留痕不足。
  等 ADR 0030/0031 外部触发：否决，owner 已明确本期要做。
- **D10-2**：仅沿用 action/operator 二选一：否决，填两个条件时只能一个生效，无法回答「某租户发生了什么」。
  再加时间范围与分页：本期否决，扩大参数、索引与测试面，超出最小纵切。
- **D10-3**：本期包含重发邀请码：否决，需新增平台账号列表端点并补齐平台账本事件，范围明显变大。
- **D10-4**：新建 Vue 平台工程：否决，新增工程/依赖/构建产物，超出本轮 UI 补齐。全部内联：否决，无法单独
  `node --check`，静态测试与维护更差。
- **D10-5**：后端加转换矩阵：否决，会修改冻结的租户状态语义并可能影响既有 B15 断言，应另开票。

## Consequences

- `/platform/` 的登录后控制台可查平台账本、列/建/启停租户，并展示一次性首管理员邀请码；平台令牌仍 15 分钟无 refresh。
- 平台审计仍是「当前账本」最近 ≤200 条，不是历史归档；H2 演示档重启即清空。
- 5 秒 operator 状态/pv 缓存与目录缓存边界沿用 ADR 0093；UI 写后重拉列表，不声明跨实例强一致。
- 契约 §4 Allowed paths 之外的文件（平台身份/守卫、租户状态服务、租户目录服务、迁移、依赖）保持不变。

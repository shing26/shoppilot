# 248 — B15-SP：平台建店 → 首管理员 → 登录 → 建坐席

Status: implemented（§6 全量验证通过，独立 Verifier 待复核；PR 待开不合并）
Blocked by: none（owner 2026-12-14 裁决 D1–D4 已冻结）

## 目标

按 `plans/b15-sp-platform-onboarding.md` v1.0 实现平台入驻链路：bootstrap、平台令牌分轨、租户目录单写源与 5s 传播、
建店事务与首管理员邀请码、员工列表/建坐席、fail-closed、双 Flyway、前端静态页、审计与测试。

## 裁决

D1 具名平台账号/令牌/审计 `authenticated=true`；D2 biz-mock 单写源 + fail-closed；
D3 一次性邀请码 + 员工列表；D4 严格保持「租户=店铺、平台不作租户」。

## Verify

见契约 §6 全部命令；证据目录 `eval/results/platform-onboarding-verify-<stamp>/`。

## Handoff notes

- 关键决策：平台令牌与租户令牌在 verify/verifyPlatform 两侧互斥；平台写租户数据时先把 Hibernate 会话
  tenant 绑到目标租户（拆出 `TenantWriteService` / `AccountActivationWriteService`），否则 `@TenantId` 行会落 PLATFORM 会话。
- 验证落点：`mvnw verify` 全量 JVM **BUILD SUCCESS 1087 tests / 190 suites 0 failures**；
  前端双端全绿（workspace 97 tests，buyer 102 tests）；覆盖率四模块全过（tool-api 46.72%）；文档五门禁全绿。
  `scripts/verify-platform-onboarding.ps1` 活体演示：**SKIP_ENV**（本机无 pwsh / 凭证），脚本语法经 5.1 Parser 校验 OK，证据登记于 `docs/EVIDENCE.md`。
- 三个现场追问：① 跨实例 5s 传播的实测是否需补多实例活体证据？② 限流默认 QPS 回退是否需在面板显式标注 fail-open 例外？
  ③ operator 停用 5s 窗口是否需要缩短（当前 5s 缓存）？

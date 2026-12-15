# 249 — B17-SP：平台审计查询页（SP-5）与租户生命周期 UI（SP-6）

Status: **implemented（本地 §6 门禁通过；PR #31 已开不合并；独立 Verifier 待复核）**

Blocked by: none（owner 2026-12-15 书面裁决 D10-1~D10-5 全取推荐；item 207 事件 e3333/e3346）

Contract: [`plans/b17-sp-audit-tenant.md`](../../../plans/b17-sp-audit-tenant.md)（v1.0 冻结）
ADR: [`0094`](../../../docs/adr/0094-platform-console-audit-and-tenant-ui.md)（owner 政策覆盖，只新增不改既有结论）

## 目标

补齐 B15-SP AC10 / §3.8 已承诺但 `/platform/` 实际未交付的产品面：

- **SP-5 平台审计查询页**：`GET /api/v1/support/platform/audit` 支持 `action` + `operator` + `objectId` + `limit` 的 AND 组合（空值忽略，`limit` 1..200，`occurredAt` 倒序）；页面只读平台账本，展示时间/动作/对象/操作人/认证/详情与空/错/401 状态。
- **SP-6 租户生命周期 UI**：租户列表、建店（首管理员一次性邀请码只显示一次）、启用/停用（DRAFT→ACTIVE、ACTIVE→DISABLED 需二次确认、DISABLED→ACTIVE）。
- **页面壳**：无构建静态 ES module（`index.html` + `app.js` + `platform.css`）；平台令牌只在模块闭包内存，401 统一回登录；不新增依赖、不改租户状态机后端语义、不含重发邀请码。

## 裁决（D10-1~D10-5）

- D10-1=A：新建 ADR 0094 记录 owner 政策覆盖，SP-5/SP-6 定位为 B15 AC10 产品面补齐。
- D10-2=A：审计查询加 `objectId` 与 AND 组合，不做时间范围/分页。
- D10-3=A：SP-6 只做 list/create/activate/disable，不含重发邀请码。
- D10-4=A：无构建静态 ES module，不新建 Vue 工程。
- D10-5=A：状态转换只在前端约束，不改 `TenantWriteService`。

## Verify

按 [`plans/b17-sp-audit-tenant.md`](../../../plans/b17-sp-audit-tenant.md) §6 全部命令执行：

- `.\mvnw.cmd -B -ntp verify`
- 定向 gateway / biz-mock 测试（§6.3）
- `node --check shoppilot-gateway/src/main/resources/static/platform/app.js`
- `python scripts/gen_status.py` / `gen_status.py --check` / `verify_doc_truth.py` / `check_coverage.py` / `check_doc_links.py` / `verify_onepager.py`
- `scripts/verify-platform-console.mjs`（缺栈/凭证/Playwright 时 exit 2，如实登记 SKIP）

## 验收项

AC1 基线/工作区；AC2 控制台壳/内存令牌/退出/刷新；AC3 401 回登录；AC4 审计默认查询与渲染；
AC5 组合过滤与 objectId；AC6 审计错误与诚实性；AC7 租户列表；AC8 建店与一次性邀请码；
AC9 建店失败分支；AC10 状态动作与二次确认；AC11 安全与秘密；AC12 静态入口与边界回归；
AC13 全量回归与文档真值；AC14 活体平台控制台冒烟；AC15 证据与交接。

## Handoff notes

- **关键决策**：平台令牌只在 `app.js` 模块闭包；页面所有服务端数据经 `textContent`/DOM 创建写入，无 `innerHTML`；邀请码只在建店 201 响应的当前 DOM/内存出现，关闭即清；审计页只读 `platform_audit_event`，文案明确「当前账本 / 最近 N 条」；SP-6 不做重发（缺平台账号发现端点且重发未写平台账本），登记后续票。
- **验证落点**：全量 `mvnw verify` 四模块 22 + 159 + 871 + 51 = **1103 tests / 191 suites**，0 failures / 0 errors / 0 skipped；定向测试与文档五门禁见 `docs/EVIDENCE.md` 的 B17-SP 条目。活体 `scripts/verify-platform-console.mjs` 需网关 + biz-mock + 平台凭证 + Playwright，若本机缺前置则按 exit 2 记 SKIP，不冒充 PASS。
- **三个现场追问**：① 审计查询在 PostgreSQL 上 `:param is null` 的 JDBC 类型推断是否与 H2 一致，需在活体栈复核？② objectId 过滤是否需要索引（当前表仅 occurred_at 索引，演示规模可接受）？③ 5 秒 operator/目录缓存窗口内 UI 写后重拉是否足以满足运营预期，还是需后续票缩短 TTL/加主动广播？

## AC14 活体补跑登记（2026-12-15，第十八批主线 A，独立 worker）

> 只追加；上面实现轮的 SKIP 记录保持历史原样。

- HEAD：`96c43b04543f7f9b278aa754a8bb230969b41dd7`；`git status --short` 见
  `eval/results/platform-console-20261215-232845/final-summary.txt`（预存 ` M mvnw.cmd` 未触碰）。
- 命令（契约 §6.7 原文）：`node scripts/verify-platform-console.mjs`，
  环境 `NODE_PATH`/`PLAYWRIGHT_BROWSERS_PATH`/`SHOPPILOT_PLATFORM_BASE` 与 shell 凭证就绪后，**EXIT 0，PASS 36 / FAIL 0**；
  stdout/stderr 未出现令牌/口令/邀请码。
- 首跑曾 EXIT 1（PASS 6/FAIL 2）：`rowFor()` 被声明为 `async`，其返回的 Promise 被 `.count()` 调用而 ABORTED，
  以及登录成功后立刻 count 列表读 0 的时序误判。owner 显式授权后仅修验收脚本（2 insertions / 1 deletion）：
  `rowFor` 去 `async`、列表 count 前 `waitFor({state:'visible',timeout:15000})`；断言、判据、产品源码与测试未改。
- 覆盖：AC2/AC3/AC4/AC6/AC7/AC8/AC9/AC10 浏览器路径逐条 PASS；证据目录
  `eval/results/platform-console-20261215-232845/`（`verify-platform-console-rerun.out`、`exit-code-rerun.txt`、
  `ac14-failure-summary.txt`、`pg-null-param-review.txt` 等）。
- PG 复核：JDBC `setNull(Types.NULL)` 在 `(:param is null or ...)` 上报 `42P18`，`setNull(Types.VARCHAR)`/`setString(null)` 正常；
  活体栈为 H2 默认档，PG 库尚无 `platform_audit_event`，repository 在 postgres profile 下未能完整复现，
  登记为未达成项，未改产品代码。详见 `docs/EVIDENCE.md` 的「AC14 活体补跑」与证据文件。

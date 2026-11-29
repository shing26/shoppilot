# round64：内部试用就绪（第二波：验收判据与存量硬化）

Round: 64（**所有者 2026-11-29 确认第二波，并按调整顺序执行**）
Status: Closed（第二波）
边界声明：本文件只冻结范围与顺序，不代表任何票已实现。每张票仍以
`plans/<id>-*.md` 的 Allowlist / AC / Verify / Forbidden 为准。

## 0. 开轮依据

- 所有者目标不变：先把开放项做起来，完善项目各部分，再通过测试体验持续迭代。
- 完成线仍是 **内部试用就绪**（ADR 0091），不是 13 项全清或生产上线。
- round63 第一波已于 2026-11-29 收口；第二波由本文件承接，不重开 round63。
- 开轮基线：`main` `9de06b2`，JVM **900 tests / 147 suites**；退款脊柱
  10/10 PASS。
- 第二波顺序（所有者调整）：**240 → 238 → 241 → 237 → 239**。一次只领取一张，
  前一票签收合并后才可领取下一票。

## 1. 票序与依赖

| 票 | 主题 | 依赖 | 交付形态 |
| --- | --- | --- | --- |
| 240 | R21：dev 矩阵连打判据与情绪调用分账 | 无 | 并发 burst + 独立情绪调用计数 + 活体 dev 读数 |
| 238 | U11：极性守卫前置稳定性 | 240 | warm 状态三次取样 + 必要时修 L2 写回/读取稳定性 |
| 241 | R15：qwen-plus gold 红点裁决 | 238 | 按所有者裁决执行 A/B/C 之一种，不混口径 |
| 237 | U8：检索降级可见性 + 旧 L1 `sourceDocs` | 241 | add-only `degraded` 字段 + 旧条目边界登记 |
| 239 | U10：压测 mix80 工装可比性 | 237 | 会话号/T1 误判两条定位，按裁决决定是否重跑 |

R1 / R3 / R8 维持登记；第三波 242–243 等第二波收口后重新确认。

**执行状态（2026-11-29）**：240 已由所有者书面签收并合并 `2ec283a`
（独立 Verifier `PASS-with-registered-unmet`，P0/P1 无）；票 238（U11）
已完成同一 warm 窗口 3/3 取样，经独立 Verifier `PASS-with-registered-unmet`
（P0/P1 无；**无代码改动**）并由所有者签收合并 `8485fc2`。票 241（R15）
按所有者 **A** 裁决执行：票 163/164/165 已含同类修复，dev 定向
**10/10 PASS**、无代码改动；已通过独立 Verifier（`PASS`，P0/P1 无），
并已由所有者签收合并 `bc50847`。票 237（U8）已实现（提交 `3da732e`），
已通过独立 Verifier（PASS，P0/P1 无），并由所有者签收合并 `5b64d37`；
同步响应与 SSE `done` 均带只增布尔 `degraded`，
旧 L1 `sourceDocs` 边界只登记不回填。窄测 42/42、全仓 **903/149**；
活体降级栈同步与 SSE 均 `degraded=true`。下一票为 239（U10）。

**239 实现状态（2026-11-29，待独立 Verifier）**：`loadtest/request_ids.py`
把 Locust 会话号改为运行 ID + PID + 单调序号、幂等键独立 UUID；
`AsyncLoadGen` 加运行级 UUID。当前 HEAD 8 条热点中唯一残留
`退款多久到账`（`UNKNOWN/NONE`）由 T0 窄正则收口为
`POLICY_RETURN`，活体 8/8 第二次 `cacheLayer=L1`；
`退款到账了吗` 仍 `ACTION_REFUND` + 槽位追问。`perf` 复跑
100/200/400：总拦截率 **0.8773 / 0.8785 / 0.8791**，
准入内命中 **0.9986 / 1.0 / 1.0**，三档 0 失败 0 限流。
全仓 **907/149**；产物
`loadtest/results/ladder-mix80-perf-20261129-134944-u10.csv`。
**边界**：`退款审核要几天` 的 gold 是 `ACTION_REFUND`，当前仍
`UNKNOWN`，本票只保证不被 T0 吸成政策。独立 Verifier 已 **PASS**
（P0/P1 无；首轮两项 P1 已整改：AsyncLoadGen 加 `workerIndex`、
AC6 三档四项补齐）；所有者 2026-11-29 书面签收，已合并 `7c6849e`，
`ci-subset` `46247429976` success。**round64 第二波五票全部收口。**

## 2. 本波共同纪律

- 判据、gold、阈值、分母、`judge()` 零触碰；不为变绿放宽断言。
- 每票先冻结契约，再在独立分支实现；独立 Verifier 亲跑，P0/P1 清零后
  所有者书面签收。
- 未达成项写实测值、归因与触发条件，不删历史证据。
- 活体证据绑定 HEAD SHA + `git status --short`；本机日志不入库，汇总与
  可复跑产物登记到 `docs/EVIDENCE.md`。

## 3. 验证与证据

每票至少：

- 窄测 → 模块测试 → `.\mvnw.cmd -B -ntp verify`；
- PowerShell 变更跑 `pwsh -NoProfile -File scripts/check-ps-syntax.ps1`；
- 文档变更跑 `python scripts/gen_status.py --check`、
  `python scripts/verify_doc_truth.py`、`python scripts/check_doc_links.py`；
- 与本票相关的活体步骤实跑，不用静态核对替代。

## 4. 完成判据

第二波完成 = 240 / 238 / 241 / 237 / 239 全部签收，且每票的
「未达成」栏只保留有触发条件的登记项；不得用「代码已合并」替代活体读数。


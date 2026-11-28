# round64：内部试用就绪（第二波：验收判据与存量硬化）

Round: 64（**所有者 2026-11-29 确认第二波，并按调整顺序执行**）
Status: Open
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
已完成同一 warm 窗口 3/3 取样并通过独立 Verifier
（`PASS-with-registered-unmet`，P0/P1 无；**无代码改动**），待所有者书面签收。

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


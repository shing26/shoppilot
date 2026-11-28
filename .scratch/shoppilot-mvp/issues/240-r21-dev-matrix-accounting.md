# 票 240：dev 矩阵连打判据与情绪调用分账（R21）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0034（情绪门）、0043（第二层限定 dev）、0091（程序范围）
Status: done（2026-11-29 所有者书面签收；独立 Verifier PASS-with-registered-unmet，P0/P1 无；合并 `2ec283a`；`ci-subset` `46177318418` success）　Claimed by: Codex　Blocked by: 无
契约：[plans/240-r21-dev-matrix-accounting.md](../../plans/240-r21-dev-matrix-accounting.md)（2026-11-29 冻结）

## What to build

修掉 dev 档 `verify-plan-actions.ps1` 的 ticket-13 连打段：

1. 把 14 发串行请求改为并发 burst，确保在买家桶 5 QPS 下真打出 429；
2. 并发后不再做逐发模型调用归因，改为 burst 窗口总增量分账
   （`llm = sentiment + triage`）+ burst 后串行 429 探针的零增量证明；
3. 新增 `shoppilot_sentiment_llm_calls_total`，让 dev 情绪门第二层
   的模型调用可独立解释；
4. 同步指标名计数与证据文档。

## 边界

- 不改限流桶容量/速率，不改 429 契约，不改判据语义。
- 不关闭情绪门第二层，不放宽「被限流请求零模型调用」。
- 不改 gold、阈值、分母、`judge()`。

## Verify

见契约 AC1–AC9。

## Handoff notes

**开票时事实（2026-11-29）**

- `scripts/verify-plan-actions.ps1` 的 ticket-13 段仍是 14 发串行；
  dev 档约 1 s/发，买家桶 5 QPS 补充速度足以覆盖，实测 0 个 429。
- 同段要求「准入请求模型调用为 0」，但 dev 情绪门对每个词典未命中请求
  多一次 LLM 分类，且当前只有 `shoppilot_llm_calls_total` 总账，
  无法把这笔调用从准入流量里分出来。
- 现有 `shoppilot_sentiment_llm_classified_total` 只在分类成功时 +1，
  不覆盖 fail-open（空正文/非 JSON/未知标签），不能当调用总账。

**实现（2026-11-29，分支 `codex/240-r21-dev-matrix-accounting`）**

- `SentimentGate` 新增 `shoppilot_sentiment_llm_calls_total` Counter：在 dev 档
  词典未命中、真正发起第二层 `llm.complete` 前 +1；成功分类与随后 fail-open
  的尝试都计；词典层定案与 local/perf 的 lexicon-only 路径不计。
  **已登记的边界**：预算闸门/故障注入在 `LlmGateway` 自己的计数器之前拦截，
  那两种形态下本计数会 +1 而 `shoppilot_llm_calls_total` 不增，分账等式只在
  健康路径成立。
- `SentimentGateTest` 在既有 10 条用例里补上调用总账断言（词典 0 / dev 成功
  与 fail-open 计尝试 / local·perf 0），没有新增测试方法，既有断言零弱化。
- `scripts/verify-plan-actions.ps1` 的 ticket-13 段：
  - 14 发串行改为 **30 发并发 burst**（`ForEach-Object -Parallel`，
    `-ThrottleLimit 30`），并发后不再逐发读模型计数；
  - burst 窗口断言 `llm = sentiment + triage`，并新增
    `sentiment = admitted`（每个准入请求恰好一次情绪分类，被限流请求 0 次）；
  - **修订 1（Verifier FAIL 后）**：删掉 burst 后的 drain + 串行 429 探针。
    `customer-qps=5` 每 200ms 回补 1 个令牌，而 dev 档一次串行请求要
    0.64–0.73s，探针天然能拿到回补令牌；Verifier 两次实测 `0×429`，drain
    压不住。改为上面的全窗口恒等式覆盖 burst 的全部 25 个 429；
  - 保留 `rate_limited` 增量 = 429 总数、拒绝请求零模型调用等原判据语义。
- `README.md` 唯一指标名计数 **79/81 → 80/82**，并登记新指标口径。
- `docs/PROJECT_PLAN.md` 不在本票 Allowlist：已验证
  `git diff 2af373f..HEAD -- docs/PROJECT_PLAN.md` 为空（上一轮越界改动已在
  修订 1 回退，累计净 diff 为零）。

**验收证据（修订 1 后重跑；提交见签收记录）**

- 窄测：`SentimentGateTest` **10/10**，0 failures / 0 errors。
- 全仓：`.\mvnw.cmd -B -ntp verify` **900 tests / 147 suites**，
  0 failures / 0 errors / 0 skipped，BUILD SUCCESS。
- 活体：`pwsh -NoProfile -File scripts/verify-plan-actions.ps1 -Profile dev`
  **全部通过**（ticket 01 / 04 / 05 / 13）。ticket-13 读数：
  - burst 30/30 返回，**25×429 + 5×200**，无其他状态码；
  - 准入 5 发全部 L1 命中；`sentiment=5`、`llm=5`、`triage=0`；
  - `sentiment=5 == admitted=5` 与 `llm=5 == sentiment 5 + triage 0`
    同时成立，覆盖全部 25 个 429；
  - `shoppilot_rate_limited_total` 增量 **25 == 25**。
  - 原始输出 `logs/round64-240-plan-dev-rev1.out` 与
    `logs/round64-240-plan-dev-rev2.out`（本机，不入库）；
    `logs/round64-240-plan-dev-final.out` 是修订前失败读数
    （`6×429` / `rate_limited=31`），不再作为本票证据引用。
- 修订 1 后连续两次重跑均通过；两次合计 token 增量 **19,601**
  （`ops/circuit` 330,244→349,845，每次约 9.8k；本地预算临时抬到 600k，
  未改仓库默认值）。
- 文档真值：`python scripts/verify_doc_truth.py`、`gen_status.py --check`、
  `check_doc_links.py` 全过；`check-ps-syntax.ps1` files=40 errors=0。

**独立 Verifier 裁决（2026-11-29，HEAD `5057e69`）**

- 结论：**PASS-with-registered-unmet**；P0 无、P1 无。
- AC1–AC8 全部 PASS；AC9 的 Verifier 部分 PASS，余下只有所有者书面签收。
- Verifier 亲跑：窄测 `SentimentGateTest` 10/10；语法门禁 files=40/errors=0；
  文档三门禁全过；`verify-plan-actions.ps1 -Profile dev` 连续两次 PASS，
  两次均为 `25×429 + 5×200`、`sentiment=5 == admitted=5`、
  `llm=5 == sentiment 5 + triage 0`、`rate_limited=25`。
- Verifier 本轮未重跑全仓 verify：`git diff 7ae1c32..HEAD -- '*.java'` 为空，
  900 tests / 147 suites 对应同一份 Java 字节码。
- Verifier 指出的两处 P2 文档漂移（`PROJECT_PLAN` 越界叙述、旧 `final.out`
  日志）已随本提交修正，不涉及代码或判据。
- Verifier 裁决时未合并、未推送、未重置预算；分支为
  `codex/240-r21-dev-matrix-accounting`（后续签收合并见下）。

**签收与合并（2026-11-29）**

- 所有者书面签收；以 `--no-ff` 合并为 `2ec283a`
  （`merge: round64 dev 矩阵分账（票 240，所有者签收）`）。
- 分支实现提交：`7ae1c32`（判据与计数器）、`5057e69`（全窗口分账）、
  `b7c43eb`（Verifier 记录与证据指针）。
- 合并与收口推送后 `ci-subset` run `46177318418` **success**
  （HEAD `946a71c`）。

**三个现场追问**

1. **预算/故障注入下的计数口径**：新计数器记的是「情绪门发起分类的尝试」，
   而总账记的是「`LlmGateway` 真正放行的调用」。预算耗尽或故障注入时两者
   会差 1；这是已登记边界，不在本票改 `LlmGateway` 的计数语义。验收前必须
   先看 `/ops/circuit` 与故障注入状态，不能拿故障态读数宣称分账失败。
2. **为什么删掉串行 429 探针**：Verifier 两次在冻结参数下都打出 `0×429`；
   这不是实现失败，是 5 QPS 桶的物理约束。修订 1 用「准入数 = 情绪分类数 +
   总调用 = 情绪 + 三分类」覆盖全部 25 个 429，比 1 个探针覆盖面更大，且不放宽
   任何判据。若未来要恢复探针，必须先给出能稳定压桶的工装，而不是改桶参数。
3. **dev 档 ticket 05 的缓存时序**：本轮 ticket 05 在检索纪元对齐后通过
   （8 个 token 帧、sync L1 命中）；此前失败的原因是 memurai 的
   `kb:epoch=1` 与 ES/Qdrant 的纪元 19 不一致，属环境，不是本轮代码引入。
   若干净环境再遇到，先查 `shoppilot:kb:epoch` 再重跑。

**未达成 / 边界**

- 本票不覆盖 local 3B（U12）与全量 29 步矩阵；只修 dev 档 ticket-13 判据与
  情绪调用分账。
- 串行 429 探针在 5 QPS 下不可稳定复现，已按修订 1 删除；不以「打不出 429」
  为由放宽任何断言。
- 分账等式依赖「热问句已缓存 + 检索纪元一致」；环境不满足时先排除环境，
  不放宽断言。


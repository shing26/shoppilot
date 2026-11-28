# 票 240 契约：dev 矩阵连打判据与情绪调用分账

- Round: 64
- 类型: 验收工装修复 + 观测面补齐（R21；ADR 0034 / 0043 / 0091）
- 开票依据: 所有者 2026-11-29「按调整的顺序进行」；round64 第二波第一票
- 证据: `logs/acceptance-run-20261127-034838.log` 的 plan 步 ticket-13
  连打在 dev 档打出 0 个 429；同段「准入请求模型调用为 0」被 dev
  情绪门第二层打破，且无独立计数可分账
- Implementer: 独立分支 `codex/240-r21-dev-matrix-accounting`
- Verifier: 独立 subagent；命令由 Verifier 亲跑
- Blocked by: 无

## 问题

`scripts/verify-plan-actions.ps1` 的 ticket-13 段用 14 发串行请求压买家桶
（`customer-qps=5`）。local 档每发约 0.2 s，能超桶；dev 档每发约 1 s，
令牌桶按 5 QPS 补充，永远打不出 429。原有「逐发前后读
`shoppilot_llm_calls_total`」的归因方法只在串行下成立，并发后会把他人的
增量记到当前请求账上。

同时，dev 情绪门位于 INTAKE、先于缓存查询，对每个词典未命中请求各发起
一次 LLM 分类。现有指标 `shoppilot_llm_calls_total` 只有总账，
`shoppilot_sentiment_llm_classified_total` 只统计成功分类，不覆盖 fail-open，
因此准入流量的模型调用无法被完整解释。

## 目标

保留判据语义，替换失效的测量方法，并补一笔可独立核对的情绪调用总账：

- 「连打必须真出 429」——用并发 burst 打出；
- 「被限流请求不产生模型调用」——用 burst 窗口总账差额 + burst 后
  串行 429 探针的逐发零增量共同证明；
- 「准入请求的模型调用可解释」——`llm = sentiment + triage`，
  残余非零即红。

## 修订 1（2026-11-29，独立 Verifier FAIL 后）

Verifier 两次亲跑证明：`customer-qps=5` 的桶每 200ms 回补 1 个令牌，而
dev 档一次串行请求要 0.64–0.73s，drain 无法稳定把桶压住，原 AC3 的
「burst 后串行 429 探针」实测 `limitedProbes=0`，不可稳定复现。

现改为**全窗口精确分账**，语义不变、覆盖面更大：

- `sentimentDelta == admitted`：每个准入请求恰好一次情绪分类，
  被限流请求 0 次；
- `llmDelta == sentimentDelta + triageDelta`：全部模型调用只来自准入请求的
  情绪门与 T0/T1 升级，没有 agent 或其他路径。

该等式覆盖 burst 的全部 429（本轮 25 个），不是只覆盖 1 个探针。
不放宽限流桶、不关闭情绪门、不改 gold/阈值/分母/`judge()`。

## Allowed paths

- `plans/240-r21-dev-matrix-accounting.md`
- `.scratch/shoppilot-mvp/issues/240-r21-dev-matrix-accounting.md`
- `.scratch/shoppilot-mvp/round64-spec-residual-hardening.md`
- `.scratch/shoppilot-mvp/README.md`
- `scripts/verify-plan-actions.ps1`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/sentiment/SentimentGate.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/sentiment/SentimentGateTest.java`
- `README.md`（仅指标名计数与 240 指标说明）
- `docs/EVIDENCE.md`
- `docs/STATUS.md`（生成）

## Acceptance criteria

- **AC1（并发 burst 真出 429）**：ticket-13 段用同一买家令牌并发发出
  至少 20 发热问句（建议 30，`ThrottleLimit` 覆盖全部），在 dev 档
  `customer-qps=5` 下实测 `limited > 0`；不允许靠降低桶容量或延长等待
  制造 429。
- **AC2（限流计数一致）**：`shoppilot_rate_limited_total` 的窗口增量
  等于 burst 与探针阶段实际收到的 429 总数；其余状态码必须为 0。
- **AC3（被限流请求零模型调用）**：burst 窗口同时满足
  `sentimentDelta == admitted`（每个准入请求恰好一次情绪分类，被限流请求
  0 次）与 `llmDelta == sentimentDelta + triageDelta`（没有 agent 或其他
  模型调用）；残余非零即红。该等式覆盖 burst 的全部 429，不再依赖不可稳定
  复现的串行探针。
- **AC4（准入调用可解释）**：上述等式同时证明准入请求的模型调用只来自
  情绪门与 T0/T1 升级；不得用「大于 0 就算解释」的弱化条件。
- **AC5（情绪调用总账）**：新增
  `shoppilot_sentiment_llm_calls_total`（Counter），在 dev 档词典未命中、
  真正发起第二层 `llm.complete` 时 +1；成功分类与随后 fail-open 的
  尝试都计；词典层定案、`local`/`perf` 的 lexicon-only 路径不计。
- **AC6（0 token 用例）**：`SentimentGateTest` 钉住 AC5 的四条路径
  （词典 0 / dev 成功 1 / dev fail-open 计尝试 / local·perf 0）；
  既有断言零弱化。
- **AC7（文档真值）**：README 唯一指标名计数从 **79/81** 更新为
  **80/82**，并登记新指标口径；`python scripts/verify_doc_truth.py`
  通过；`docs/STATUS.md` 由脚本重生成且 `--check` 通过。
- **AC8（回归与活体）**：
  `.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test` 与
  `.\mvnw.cmd -B -ntp verify` BUILD SUCCESS；
  `pwsh -NoProfile -File scripts/check-ps-syntax.ps1` 通过；
  `pwsh -NoProfile -File scripts/verify-plan-actions.ps1 -Profile dev`
  的 ticket-13 段 PASS 并留下可复跑的原始输出。
- **AC9（流程）**：独立 Verifier 亲跑 AC1–AC8，P0/P1 清零；
  所有者书面签收后才合并。

## Forbidden

- 不改 `customer-qps` / `ip-qps` / 桶实现来制造 429。
- 不把并发归因退化成「窗口总增量大于 0 就算解释」。
- 不删除、跳过或弱化任何既有断言；不改 gold、阈值、分母、`judge()`。
- 不把情绪门第二层关掉或只在 dev 之外启用。
- 不把未实跑的活体步骤写成 PASS；预算或故障注入拦截导致分账等式
  不成立时，先排除该故障面再重跑，不得改判据。

## Verify

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test
.\mvnw.cmd -B -ntp verify
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
python scripts/gen_status.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_doc_links.py
pwsh -NoProfile -File scripts/verify-plan-actions.ps1 -Profile dev
```


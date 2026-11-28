# 票 240：dev 矩阵连打判据与情绪调用分账（R21）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0034（情绪门）、0043（第二层限定 dev）、0091（程序范围）
Status: ready-for-agent　Claimed by: Codex　Blocked by: 无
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


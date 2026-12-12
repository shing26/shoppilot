# 247 — B14-SP：知识修订发布即生效

Status: **in progress**（2026-12-13 起实现；契约 v1.0.1 冻结）

GitHub 外部链接：[#26](https://github.com/shing26/shoppilot/issues/26)（仓内 tracker 序号 247 与 GitHub issue 号是两套编号；D5 裁决）。

Contract: [`plans/b14-sp-knowledge-publish.md`](../../plans/b14-sp-knowledge-publish.md)（冻结 v1.0.1 @ `37089c0`：v1.0 冻结 `61880d3` + §4.4 迁移 V14→V15 修正）。
ADR: [`0092`](../../docs/adr/0092-knowledge-publish-immediate.md)（覆盖 ADR 0078 Decision 2 / 0079 Non-goals；旧文只加 superseded 指针）。

## What to build

把「知识修订发布」改成一条端到端纵切：发布动作 → biz-mock DRAFT→PUBLISHED + publishState PENDING →
网关持 `shoppilot:kb:publish:lock`（Redisson）→ 单条切分/向量化 → Qdrant + ES 双写(target) →
`kbEpoch.bump()` 必须等于 target → `EFFECTIVE` / `FAILED` + 回滚；失败原 id 重试；前端三态 +
买家下一次提问命中新条款。两道人工门、ADR 0039 正文红线、退款状态机/WriteClaimGuard/gold/阈值/降级语义全部不动。

## Blocked by

- D1 冻结硬闸门：已由 owner 2026-12-13 书面裁决解除（ADR 0092 覆盖 0078/0079，旧 ADR 只加指针，
  registered-debt / round44 spec 同步）。
- D2 审计动作：已裁决新增 `KNOWLEDGE_REVISION_EFFECTIVE` / `KNOWLEDGE_REVISION_PUBLISH_FAILED`。
- D3 rebase 到 origin/main `5139d3f`：已完成；冻结基线 `61880d3`，v1.0.1 `37089c0`。
- D4 撤稿/删除：本轮不做，终态 + 改稿新行，写进 EVIDENCE 与风险边界。
- D5 issue 号：仓内 247、GitHub #26。

## Verify

按契约 §6 全部命令逐条执行并记录到 `eval/results/knowledge-publish-<UTC-stamp>/commands.log`；
AC1–AC10 逐条证据见同目录。演示脚本 `pwsh -NoProfile -File scripts/verify-knowledge-publish.ps1`。

## 验收项

AC1 发布即生效 / AC2 双写完整性 / AC3 纪元并发不变量 / AC4 幂等重试撤稿 / AC5 三态与鉴权审计 /
AC6 不变量回归 / AC7 JVM 只增不减 / AC8 前端与产物 / AC9 真值门禁 / AC10 演示脚本可复现。

## Handoff notes

（实现收尾补：关键决策、验证落点、三个现场追问。）

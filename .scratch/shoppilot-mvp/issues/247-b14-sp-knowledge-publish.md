# 247 — B14-SP：知识修订发布即生效

Status: **implemented（v1.1 完整快照重建；2026-12-13；本地 §6 全绿 + 活体演示 ALL PASS；独立 Verifier 待复核）**

GitHub 外部链接：[#26](https://github.com/shing26/shoppilot/issues/26)（仓内 tracker 序号 247 与 GitHub issue 号是两套编号；D5 裁决）。

Contract: [`plans/b14-sp-knowledge-publish.md`](../../plans/b14-sp-knowledge-publish.md)（v1.1 @ `af2e8d1`：发布改为新纪元完整快照重建；v1.0.1 冻结 `37089c0`）。
ADR: [`0092`](../../docs/adr/0092-knowledge-publish-immediate.md)（覆盖 ADR 0078 Decision 2 / 0079 Non-goals；旧文只加 superseded 指针）。

## What to build

把「知识修订发布」改成一条端到端纵切：发布动作 → biz-mock DRAFT→PUBLISHED + publishState PENDING →
网关持 `shoppilot:kb:publish:lock`（Redisson）→ 调用共享 `KnowledgeSnapshotIngest` 以「文件语料 + 全部 PUBLISHED 修订」重建 target 纪元完整快照 → Qdrant + ES 双写(target) →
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

**关键决策与实现落点（v1.1）**

- owner 2026-12-13 裁决：v1.0.1「发布只写单条修订」会让旧语料在精确 `kb_epoch` 过滤下被挤出
  可见范围（Verifier 实测旧政策引用 5→0），必须先修再合并。
- 新增共享 `KnowledgeSnapshotIngest`（`shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/`）：
  文件语料 + 全部 `PUBLISHED` 修订 → `MarkdownChunker(target)` → `embedWarmup` → Qdrant + ES
  分批双写；`build(target)` 返回 docs / revisions / chunks / ruleIds，`rollback(target, ruleIds)`
  按 target 清理两路并在失败时抛出，由调用方记 `rollback_pending`。`IngestRunner` 与
  `KnowledgePublishService` 共用同一构建器。
- 发布流程：取 `shoppilot:kb:publish:lock` → `target = kbEpoch.current() + 1` → `build(target)` →
  `bumpTo(target)` 且显式校验 `bumped == target` → `EFFECTIVE`；任一步失败 `rollback` → `FAILED`
  （回滚失败带 `rollback_pending` 文本），原 id 可重试。单条写入分支删除；测试 seam 由 `Sink`
  换成 `SnapshotPort`。
- 精确纪元过滤、前端三态、审计与幂等语义不变。`KnowledgeRevisionSource.fetchPublished` 过滤未动
  （历史上 `FAILED` 的修订日后被全量 ingest 纳入的问题登记为 issue #28）。
- 边界：不改 `HybridRetriever` / 缓存 / 退款状态机 / gold / 阈值；无新依赖、无新表；V1–V15 未动。

**验证落点（v1.1，最终工作树）**

- 全量 `.\mvnw.cmd -B -ntp verify` **BUILD SUCCESS，967 tests / 163 suites，0/0/0**
  （tool-api 13 + biz-mock 127 + gateway 776 + ticket 51）；覆盖率 LINE 41.56 / 86.35 / 71.61 / 78.24。
- 定向全 exit 0：`KnowledgePublishServiceTest` 9、`KnowledgeSnapshotIngestTest` 4、
  `IngestRunnerPublishRaceTest` 1、`KnowledgeRevisionPublishStateTest` 6、
  `OpsControllerKnowledgePublishTest` 7。
- 文档四件套 exit 0；前端 `npm ci/typecheck/test/build` exit 0（92 tests，产物无漂移）；
  PS 语法 43 files / 0 errors。
- 活体 `scripts/verify-knowledge-publish.ps1` **ALL PASS 31/31、97.1s**，证据
  `eval/results/knowledge-publish-20261213-130905/`（summary.json/md、commands.log、section6.log）。
  关键读数：成功发布 target=36/kbEpoch=36，target 两路各 112 块（37 文件 + 1 PUBLISHED 修订），
  耗时 41.2s；旧政策引用 **5→5**；新条款 citations=6 且命中新 ruleId，L1 复问仍命中；
  失败 target=37 时纪元保持 36、两路本次新块 0，重试 43.2s 到 37；审计 1/1/1；
  计数器 Δfiled=2 / published=2 / retried=1 / effective=2；409 幂等；三态文案在 serving bundle。
- 第一次尝试 `eval/results/knowledge-publish-20261213-124627/` 因栈重启后 ES 为空（docs=0）
  在 check 1 失败，先 `scripts/ingest.ps1`（113 块，纪元 32→33）后复跑通过；该目录保留。
  另两次尝试（13:05:04 / 13:07:46）是本机控制台信号杀掉网关/biz-mock 进程导致连接失败，
  为空目录，与服务健康或代码无关，不计入结果。

**三个现场追问**

1. 同步完整快照重建把 41–44s 带进发布 HTTP 请求（锁 lease 180s）。产品上接受工作台
   「发布中…」的长等待，还是要改成异步任务 + 轮询？大语料/慢模型的超时边界需 owner 定。
2. 多实例 `KbEpoch` 仍有最多 5 秒陈旧窗口，本轮只有单实例活体证据；是否补一组双实例 live 用例？
3. `audit_event.detail` 255 截断与 Qdrant 回滚失败 `rollback_pending` 无自动 GC，是否各开一张
   运维/数据清理票？

# 247 — B14-SP：知识修订发布即生效

Status: **implemented**（2026-12-13；本地 §6 全绿 + 活体演示 ALL PASS；独立 Verifier 待复核）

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

**关键决策与实现落点**

- biz-mock 发布受理只把修订置 `PUBLISHED + PENDING`（V15 三列：publish_state /
  publish_target_epoch / publish_error），编排在网关同一请求内完成：`KnowledgePublishService`
  取 `shoppilot:kb:publish:lock`（与全量 ingest 共用同一把 Redisson 锁）→ 单条
  Markdown 切分 + `EmbeddingClient.embedWarmup` → Qdrant + ES 双写 `kb_epoch=target` →
  `KbEpoch.bumpTo(target)` 校验推进值 → `EFFECTIVE`；任一路失败回滚 Qdrant、落 `FAILED`、
  纪元不变，原 id 可重试。取锁超时 / 读取修订失败同样回报 FAILED，避免行永久停在 PENDING。
- 新增审计 `KNOWLEDGE_REVISION_EFFECTIVE` / `KNOWLEDGE_REVISION_PUBLISH_FAILED`；
  detail 含 `targetEpoch / kbEpoch / result`。FAILED 的 `kbEpoch` 是失败时现值（不是 target），
  且整条 detail 截断到 `audit_event.detail` 的 255 列宽（长 ES 错误不再丢审计事件）。
- 前端三态：`发布中…` / `已生效（纪元 N）` / `失败，可重试`；仅 FAILED 显示重试。
  旧文案「需重跑 ingest」在 allowed paths 内零残留。
- Qdrant 回滚 filter 的 `kb_epoch` 必须传数字（integer 字段给字符串会静默零删）；
  已在 `KnowledgePublishService` 内直接拼 filter，`QdrantRestClient` 保持契约「不改」。

**验证落点**

- §6 全量：`.\mvnw.cmd -B -ntp verify` **963 tests / 162 suites，0/0/0**（tool-api 13 +
  biz-mock 127 + gateway 772 + ticket 51）；覆盖率 LINE 41.56 / 86.14 / 71.73 / 78.24（棘轮 OK）。
- 定向：`KnowledgePublishServiceTest` 9、`KbEpochTest` 5、`IngestRunnerPublishRaceTest` 1、
  `OpsControllerKnowledgePublishTest` 7、`KnowledgeRevisionPublishStateTest` 6，全绿。
- 文档门禁四件套 exit 0；前端 `npm ci/typecheck/test/build` 全绿；PS 语法 43 files / 0 errors。
- 活体：`scripts/verify-knowledge-publish.ps1` **ALL PASS（29/29，17.5s）**，证据
  `eval/results/knowledge-publish-20261213-045553/`（summary.json/md、commands.log、section6.log）。
  关键读数：纪元 25→26（成功）/ 失败保持 26 / 重试 →27；两路各 1 块同集；买家提问命中新
  ruleId（L1 复问仍命中）；ES 写块 seam → 502 → FAILED → 解除后重试 EFFECTIVE；
  409 `revision.effective`；三条审计各 1；计数器 Δ2/2/1/2。

**三个现场追问**

1. 精确 `kb_epoch` 过滤 + 单条发布只写本条：发布后其余语料在下次全量 ingest 前不可检索
   （演示实测旧政策引用 5 → 0）。这是契约设计的直接后果——产品上接受，还是要一张
   「发布后自动全量重建 / 双纪元读」的后续票？
2. 多实例 `KbEpoch` 有最多 5 秒陈旧窗口，本轮只有单实例活体证据；是否需要一组双实例
   live 用例（发布后另一实例 ≤5 秒仍读旧纪元）？
3. `audit_event.detail` 只有 `VARCHAR(255)`，FAILED 的长错误会被截断（完整错误留在
   `revision.publish_error`）；是否需要扩列或把 detail 拆成结构化列？

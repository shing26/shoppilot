# 250 — B19-SP：失败发布的修订不得被后续快照 / 全量 ingest 收录（GitHub issue #28）

Status: **implemented（本地 §6 全绿；PR #35 已开不合并；独立 Verifier 待复核）**

GitHub issue: [#28](https://github.com/shing26/shoppilot/issues/28)

Contract: [`plans/b19-sp-issue28.md`](../../../plans/b19-sp-issue28.md)（v1.0 冻结；owner 2026-12-16 裁决 D1–D5 全取推荐 A/A/A/A/A，item 217 事件 e3478）
ADR: [`0092`](../../../docs/adr/0092-knowledge-publish-immediate.md)（2026-12-16 Clarification 小节，不改 Decision 原文）

## What to build

修复 issue #28：biz-mock 发布受理后 `status=PUBLISHED + publishState=PENDING`，`markFailed` 只改 `publishState=FAILED`、不回退 `status`；原拉取口只看 `status=PUBLISHED` 且投影丢失 `publishState`，导致 `FAILED` 与非在途孤儿 `PENDING` 会被下一次全量 ingest 或任意其他修订发布触发的完整快照重建悄悄收录。

修复纵切（按冻结契约 v1.0）：

- **biz-mock 投影**：admin ingest 拉取口 `GET /api/admin/knowledge/revisions` 仍返回全部 `status=PUBLISHED` 行（不改 `WHERE` 语义），但 native 投影带出真实 `publish_state` / `publish_target_epoch`；`toView` 填充 `publishState` / `publishTargetEpoch`（历史行为 `null`）。
- **网关拉取筛选**：`KnowledgeRevisionSource.fetchPublished()` 返回 `FetchResult(revisions, skipped)`；只收 `EFFECTIVE` 与历史 `NULL`，`PENDING` / `FAILED` / 未知非空值 fail-closed 跳过并列入 `SkippedRevision(id, tenantId, publishState)`；未知值另 `log.warn`；拉取失败仍抛 `IllegalStateException` 中止入库。
- **快照与在途纳入**：`KnowledgeSnapshotIngest.Snapshot` 增加 `skippedRevisions`；`build(long target, Revision inFlight)` 按 id 去重合并 `inFlight` 并从 skipped 移除；全量 `IngestRunner` 调 `build(target, null)`，完成日志显式打印跳过计数与明细；`KnowledgePublishService.SnapshotPort.build(target, inFlight)` 由 `runLocked` 传入锁内已取的 `PublishStateClient.Revision`（`feedbackId` 不参与切块，填空串）。
- **文档**：`docs/CODE_MAP.md`、`docs/EVIDENCE.md`、`plans/b14-sp-knowledge-publish.md` §11、ADR 0092 Clarification 同步口径。

不变量：失败不生效；在途不丢失（本次发布只进一次）；历史 `publish_state IS NULL` 继续收录；跳过不静默；不阻断入库；不改 `status` 枚举 / `retry` 语义 / 检索 / 缓存 / 前端 / 迁移 / 依赖；不改既有 ADR Decision 原文。

## Blocked by

- none。owner 2026-12-16 已书面裁决 D1–D5 全取推荐（item 217 事件 e3478），契约 v1.0 已冻结。

## Verify

按 [`plans/b19-sp-issue28.md`](../../../plans/b19-sp-issue28.md) §6 全部命令逐条执行，读数与证据边界见 `docs/EVIDENCE.md` 的 B19-SP 条目：

- `.\mvnw.cmd -B -ntp verify`（本机 Git Bash 等价 `bash ./mvnw -B -ntp verify`）
- 定向 `KnowledgeRevisionSourceTest` / `KnowledgeSnapshotIngestTest` / `KnowledgePublishServiceTest` / `IngestRunnerPublishRaceTest` / `KnowledgeRevisionTest` / `KnowledgeRevisionPublishStateTest` / `OpsControllerKnowledgePublishTest`
- `python scripts/gen_status.py --check`、`verify_doc_truth.py`、`check_doc_links.py`、`check_coverage.py`、`verify_onepager.py`
- 前端 `frontend-workspace` 的 `npm run typecheck` / `npm test` / `npm run build`（未改前端，产物应零字节漂移）
- 可选活体：`scripts/verify-knowledge-backflow.mjs` / `verify-knowledge-publish.ps1`（本机无栈/缺前置时如实登记未执行）

## 验收项

AC1 拉取筛选语义（EFFECTIVE/历史 NULL 收录，FAILED/PENDING/未知 fail-closed 跳过并报告，行数守恒，失败语义不变）；
AC2 FAILED/非在途 PENDING 不进入快照与两路索引，Snapshot/IngestRunner 日志显式报告；
AC3 发布路径在途修订纳入且去重，不夹带既有 FAILED，锁/回滚/回报顺序不变；
AC4 管理端投影真实 publishState/publishTargetEpoch（PENDING/FAILED/EFFECTIVE/历史 NULL），UI 既有三态不回归；
AC5 历史兼容与终态不变（DRAFT/REJECTED 不进入，无新迁移/表/列/依赖）；
AC6 不变量回归（检索/缓存/状态机/回滚/共用锁与构建器不变）；
AC7 全量 JVM、文档真值/链接/覆盖率/一页纸与前端门禁全绿，测试只增不减；
AC8 EVIDENCE、CODE_MAP、b14 §11、ADR Clarification、tracker 票与交接证据。

## Handoff notes

- **关键决策（owner item 217 裁决 D1–D5 全取推荐）**：D1=A 在网关 ingest 侧筛选，biz-mock 只补 admin 投影不改 `status` 过滤语义（既有 admin 契约、`KnowledgeRevisionTest` 与 `verify-knowledge-backflow.mjs` 不破）；D2=A 只收 `publishState ∈ {NULL, EFFECTIVE}`，`PENDING`/`FAILED`/未知值 fail-closed 跳过并报告，未知值 `log.warn`，不阻断本纪元；D3=A `SnapshotPort.build(long, Revision inFlight)`，发布编排把锁内已取的修订作为在途入参，`KnowledgeSnapshotIngest` 按 id 去重合并，全量 ingest 传 `null`；D4=A 日志 + `Snapshot.skippedRevisions`（id/tenantId/publishState）结构化报告，不新增指标名或审计动作；D5=A 新契约 + EVIDENCE + CODE_MAP + b14 §11 澄清行 + ADR 0092 Clarification（不改 Decision 原文）。
- **实现落点**：`KnowledgeRevisionRepository`（native 投影增 `publish_state`/`publish_target_epoch`）、`KnowledgeRevisionService.toView(PublishedRevisionRow)`；`KnowledgeRevisionSource`（`Revision.publishState`、`SkippedRevision`、`FetchResult`）、`KnowledgeSnapshotIngest`（`Snapshot.skippedRevisions`、`build(target, inFlight)` 去重/从 skipped 移除）、`KnowledgePublishService`（`SnapshotPort` 新签名 + `runLocked` 传 `toRevision(revision)`）、`IngestRunner`（`build(target, null)` + 完成日志 skipped 计数/明细）。
- **验证落点**：见 `docs/EVIDENCE.md` B19-SP 条目（含全量 `bash ./mvnw -B -ntp verify` 读数、定向命令、文档五门禁、前端三件套、卫生检查）；新增测试覆盖 AC1–AC4：`KnowledgeRevisionSourceTest.filtersNonEffectiveRevisionsAndReportsSkipped`、`KnowledgeSnapshotIngestTest` 的 FAILED/PENDING 真实源集成、在途纳入/去重、IngestRunner skipped 日志、发布路径在途+FAILED 排除、biz-mock admin 投影（含历史 NULL 行）。
- **边界（未做项照登）**：不追溯清理修复前已进入旧纪元/当前纪元的块（B5）；孤儿 `PENDING` 无自动收敛入口、仍不可 retry（B4，另开票）；未知状态按 fail-closed 跳过并告警（B8）；未跑活体栈，FAILED 在真实 ES/Qdrant 缺席仅由 mock 双路捕获断言证明，活体读数未执行。
- **三个现场追问**：① 修复前已写入旧纪元的 `FAILED` 修订块是否需要在下次成功发布后做一次定向清理/重建运维票？② 孤儿 `PENDING` 行（进程崩溃/回报失败只打日志）是否要加超时自动转 `FAILED` 可重试的运维机制或工作台提示？③ 未来若新增合法 `publishState` 值，筛选白名单需要同步更新；是否要把合法枚举收敛到共享契约常量/代码生成，避免 biz-mock 与网关两侧漏同步？

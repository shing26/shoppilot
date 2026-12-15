# B19-SP 契约：失败发布的修订不得被后续快照 / 全量 ingest 收录（GitHub issue #28）

> **状态：已冻结 v1.0（2026-12-16）。owner 裁决 D1=A、D2=A、D3=A、D4=A、D5=A（全部取推荐，item 217 事件 e3478）。D1=A 网关 ingest 侧筛选 + biz-mock 仅补投影；D2=A 只收录 publishState ∈ {NULL, EFFECTIVE}，PENDING/FAILED/未知 fail-closed 跳过并报告；D3=A SnapshotPort.build 加 inFlight 入参（全量 ingest 传 null）；D4=A 日志 + Snapshot 结构化 skipped 字段；D5=A 新契约 + EVIDENCE + CODE_MAP + b14 §11 追加澄清行 + ADR 0092 追加 Clarification（不改 Decision 原文）。实现方按本契约开工。**
> **基线：** 勘察实测 `a403bf2`（PR #32 Logback 合入）；冻结时经 GitHub API 补验真 origin/main = `0bd08cee437bec3decf8a9bfd55ab5fab593df02`（另含 PR #33 措辞同步与 PR #34 AC14 补跑——涉及 EVIDENCE/ADR 0078/0079/KnowledgeRevisionService 注释/verify-platform-console.mjs，均在本契约 §4 Allowed paths 或 D5 文档同步面内，不与本修复代码冲突）。实现轮开工前先 fetch/rebase 到 0bd08ce 或更新，并在汇报写明实测基线与受影响行号的复核结果。
> **缺陷票：** <https://github.com/shing26/shoppilot/issues/28>「B14-SP follow-up: 失败发布的修订会被下一次全量 ingest 收录（UI 仍显示失败）」，状态 OPEN、0 评论。
> **相关底座：** ADR 0092 v1.1、契约 `plans/b14-sp-knowledge-publish.md` v1.1、票 247（`implemented`）、票 249（B17-SP 平台控制台，已合入基线）。
> **已冻结：** 本契约 v1.0 已按 owner 2026-12-16 书面裁决（item 217，D1–D5 全取推荐）冻结；实现方按 §9 顺序开工，实现轮先提交本冻结契约再实现。

---

## 0. 一句话

`KnowledgeRevisionService` 在发布受理时把修订写成 `status=PUBLISHED + publishState=PENDING`，失败回报 `markFailed` 只改 `publishState=FAILED`、**不回退 `status`**；而 ingest 拉取口与 `KnowledgeRevisionSource.fetchPublished()` 只看 `status=PUBLISHED`，不看 `publishState`。于是 `FAILED`（以及任何残留 `PENDING`）修订会被下一次全量 ingest，**乃至下一次任意修订的成功发布触发的完整快照重建**，悄悄重新收录进新纪元并变为可检索，而工作台仍显示「失败，可重试」。修复目标：快照构建只收录 `EFFECTIVE` 与 V15 之前无 `publish_state` 的历史行；`FAILED` / 非在途 `PENDING` 被跳过并显式报告；**发布路径的在途 `PENDING` 修订必须被显式纳入它自己那次快照**（否则 B14-SP AC1 当场回退）。

---

## 1. 背景与纵切定义

### 1.1 缺陷来源

- 来源：B14-SP v1.1 落地后，Verifier 报告 §5.4 登记的后续项（票 247 Handoff notes 亦点名，见 `.scratch/shoppilot-mvp/issues/247-b14-sp-knowledge-publish.md:51-52`）；`docs/EVIDENCE.md:975-976` 明确写「未改 `KnowledgeRevisionSource.fetchPublished` 过滤：历史上 `FAILED` 的修订日后被全量 ingest 纳入的问题不在本轮范围，登记为 issue #28」。
- owner 2026-12-13 裁决「另开票修」；本票为该 follow-up 的契约起草。

### 1.2 纵切定义（窄）

```
biz-mock admin ingest 拉取口只补投影字段（不改 status 过滤语义）
  → 网关 KnowledgeRevisionSource 解析 publishState 并按「EFFECTIVE + 历史 NULL」筛选，显式返回 skipped 清单
  → KnowledgeSnapshotIngest 构建完整快照时只切入选中的修订，并接受发布编排传入的在途修订（去重）
  → 全量 IngestRunner 与发布编排 KnowledgePublishService 共用同一筛选语义
  → 日志 / Snapshot 结果显式列出被跳过修订；UI 状态（FAILED / 发布中… / 已生效）与检索语料保持一致
```

不变量：

- **失败不生效**：`publishState=FAILED` 的修订在其被重试成功之前，不得进入任何新纪元（无论是全量 ingest 还是其他修订的发布重建）。
- **在途不丢失**：发布编排持锁内构建 target 快照时，正在发布的这条（`PENDING`）必须进入本次快照，且只进一次；集合 = 全部 `EFFECTIVE` + 全部历史 `NULL` + 本次在途修订。
- **历史兼容**：V15 之前 `publish_state IS NULL` 且 `status=PUBLISHED` 的行继续收录（它们没有失败概念，不得因新过滤被摘掉）。
- **不静默**：被跳过的修订在日志与 `Snapshot` 结果中按 id + `publishState` 列出；拉取失败仍按原语义中止入库。
- **不动检索/缓存/状态机主语义**：不改 `HybridRetriever`、RRF、缓存键、`status` 枚举、ADR 0092 的三态与重试语义、gold/阈值/分母。

---

## 2. 现状勘察（全部 file:line，基线 `a403bf2`）

### 2.1 状态机：`FAILED` / `PENDING` 行仍是 `status=PUBLISHED`

| 事实 | 落点 |
| --- | --- |
| 发布受理先置 `status=PUBLISHED`、`publishState=PENDING` | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java:99-113`（`publish()`）→ `:127-136`（`acceptPublish()`：`:128` `status=PUBLISHED`、`:129` `publishState=PENDING`） |
| 成功回报才置 `EFFECTIVE`，并记录 `publishTargetEpoch` | 同文件 `:156-169`（`markEffective()`：`:162` `publishState=EFFECTIVE`、`:163` `publishTargetEpoch`） |
| 失败回报只置 `FAILED`，**`status` 保持 `PUBLISHED`**，`publishTargetEpoch` 同样被写入 | 同文件 `:171-188`（`markFailed()`：`:178` `publishState=FAILED`、`:179` `publishTargetEpoch`、`:180` `publishError`）；`status` 未改 |
| 重试只接受 `status=PUBLISHED && publishState=FAILED`，重试后同样回 `PENDING` | 同文件 `:117-124`（`:120` 条件）→ `:126-135` |
| `REJECTED` 只能从 `DRAFT` 进入，故 `status=REJECTED` 不会被 `status=PUBLISHED` 查询命中 | 同文件 `:137-148`（`reject()`）→ `:232-238`（`transition()` `:234` 要求 `DRAFT`） |
| `PENDING` 可能成为孤儿：编排前失败会尽力 `markFailed`，但回报失败只打日志，行会留在 `PENDING` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KnowledgePublishService.java:107-115`（`reportFailedQuietly` 捕获 `RuntimeException` 仅 `log.error`）；另进程崩溃/强杀也会留下 `status=PUBLISHED + publishState=PENDING` |
| 列定义：V15 只 `ALTER TABLE` 加三列，无默认值，`publish_state` 可空（历史行为 NULL） | `shoppilot-biz-mock/src/main/resources/db/migration/V15__knowledge_publish_state.sql:14-16`；PostgreSQL 同义 `db/migration-postgresql/V15__knowledge_publish_state.sql:5-7` |

### 2.2 拉取口：只按 `status = 'PUBLISHED'`，且投影丢了 `publishState`

| 事实 | 落点 |
| --- | --- |
| biz-mock ingest 拉取口 `GET /api/admin/knowledge/revisions` | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/KnowledgeRevisionController.java:158-165` |
| 服务层调用 `findAllByStatusAcrossTenants("PUBLISHED")` | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java:191-196`（`:194`） |
| 仓储 native 查询 **只**有 `where status = :status`，无 `publish_state` 条件 | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/KnowledgeRevisionRepository.java:23-31`（`:28`）；投影 `PublishedRevisionRow` `:37-55` 亦无 `publishState` |
| 投影转 `RevisionView` 时把 `publishState / publishTargetEpoch / publishError` 全置 `null`，管理端响应**当前不含真实子状态** | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java:274-278`（`:277` 三个 `null`）；`RevisionView` 定义 `:280-284` |
| 网关拉取源 `KnowledgeRevisionSource.fetchPublished()` 只解析 id/tenant/feedback/title/body/intent/domain/scope，`Revision` record 无 `publishState` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSource.java:30-31`（record）、`:44-82`（请求路径 `:49`，字段解析 `:72-75`） |
| 拉取失败语义：非 200 / 不可达 / 非数组 / 坏形状都抛 `IllegalStateException`，中止入库 | 同文件 `:55-63`、`:64-81`；`KnowledgeSnapshotIngest.java:106-107` 注释亦明写「先拉、失败即中止」 |

### 2.3 快照构建与两条调用路径（放大后的影响面）

| 事实 | 落点 |
| --- | --- |
| `KnowledgeSnapshotIngest.build(target)` 拉取 `fetchPublished()` 后**全量**切块，不区分 `publishState` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngest.java:98-168`（拉取 `:107`；文件语料 `:118-124`；修订切块 `:125-130`；计数日志 `:131-132`） |
| 全量 ingest 路径：持 `shoppilot:kb:publish:lock` → `target = current + 1` → `build(target)` → `bumpTo(target)` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/IngestRunner.java:71-86`（锁）、`:89-101`（`ingestLocked()`，build `:92`，bump `:94`） |
| **发布路径也共用同一快照构建器**：编排在 biz-mock 受理（行已 `PENDING`）之后持同一把锁调用 `snapshot.build(target)`，再 bump、最后才 `markEffective` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java:205-215`（先 `guardedBizMock` 调 biz-mock publish `:208`，再 `orchestratePublish` `:214`）；`KnowledgePublishService.java:66-94`（取锁 `:71`、`fetch(revisionId)` `:75`、`target` `:76`）与 `:129-169`（`runLocked()`：`build(target)` `:135`、`bumpTo(target)` `:139`、`markEffective` `:144`） |
| 因此缺陷不止「下一次全量 ingest」：**任意一条其他修订成功发布**时重建完整快照，也会把 `FAILED` 修订一并带进新纪元；`PENDING` 孤儿同理 | 由 `KnowledgePublishService.java:135` 与 `KnowledgeSnapshotIngest.java:107` 直接组合得出，无需额外代码路径 |
| 失败回滚按 target 纪元删两路块，不涉及旧纪元/历史快照 | `KnowledgeSnapshotIngest.java:158-166`、`:174-182`；`KnowledgePublishService.java:148-168` |
| 快照结果 `Snapshot` 记录只有 docs/revisions/chunks/ruleIds/scopeCounts/intentCounts，无「被跳过修订」字段 | `KnowledgeSnapshotIngest.java:63-66` |

### 2.4 关键交互（修复必须防回退的点）

- 发布编排在 `snapshot.build(target)` 时，刚被受理的修订行**正处于 `PENDING`**（`KnowledgeRevisionService.java:129`），`markEffective` 发生在 `bumpTo` 之后（`KnowledgePublishService.java:139-144`）。
- 因此「只要 `EFFECTIVE`」的简单过滤会**把正在发布的这条排除在它自己的新纪元快照之外**：bump 成功后行变 `EFFECTIVE`，但 target 纪元里没有它的块，B14-SP AC1「发布后下一次提问即引用新条款」会直接回退。
- 现有发布路径之所以能把新条款写进快照，正是因为它现在不过滤、把 `PENDING` 行也拉进来了；修复必须把「在途修订」作为显式入参补回。
- `KnowledgePublishService.publish()` 在锁内已经通过 `PublishStateClient.fetch(revisionId)` 拿到了该修订的 `id/tenantId/title/body/intent/domain/scope`（`PublishStateClient.java:39-52`、`:128-131`；`:75`），但 `SnapshotPort.build(long target)` 的接口（`KnowledgePublishService.java:185-189`）没有传它。

### 2.5 UI 与用户可见状态

| 事实 | 落点 |
| --- | --- |
| 工作台修订列表来自租户口 `GET /api/knowledge/revisions`，按 `revision.publishState` 渲染三态 | `frontend-workspace/src/components/KnowledgeView.vue:71-84`（`published` / `effective` 过滤）、`:112-137`（`publishStateOf` / `canRetry`）、`:370-390`（`publish-state` 区块与 retry 按钮） |
| `FAILED` 显示「失败，可重试」+ `publishError`；`PENDING` 显示「发布中…」；历史 `null` 显示「已发布，不冒充已生效」 | 同文件 `:117-128`；前端类型 `frontend-workspace/src/api.ts:424-451`（`publishState` `:446`） |
| 现有前端测试已覆盖三态与历史行 | `frontend-workspace/src/components/KnowledgeView.test.ts:185-230`（PENDING `:185`、EFFECTIVE `:197`、FAILED `:207-218`、legacy null `:224-226`） |
| 缺陷期间 UI 显示 `FAILED`，但检索快照已收录其正文：状态口径（`publishState`）与语料口径（`status`）不一致 | 上述 2.1–2.3 合成 |

### 2.6 既有测试与脚本（回归面）

| 测试 / 脚本 | 与本票的关系 | 落点 |
| --- | --- | --- |
| `KnowledgeRevisionSourceTest` | 4 条拉取语义用例（解析 / 非 2xx / 不可达 / 坏形状）+ 1 条 ingest 中止用例；JSON 夹具无 `publishState` 字段，修复后必须按「缺省 = 历史 NULL = 收录」兼容，并新增过滤用例 | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSourceTest.java:47-56`（夹具）、`:96-112`（解析，断言 `hasSize(2)`）、`:114-146`、`:153-187` |
| `KnowledgeSnapshotIngestTest` | 断言快照 = 文件语料 + 全部 mock 返回的修订；修复后 `Snapshot` 结构/语义变化需同步并新增 FAILED/PENDING/legacy 覆盖 | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngestTest.java:46-86`、`:129-147` |
| `KnowledgePublishServiceTest` | `FakeSnapshot implements SnapshotPort` 只实现 `build(long target)`；若 `SnapshotPort` 加在途修订入参，此处需机械适配 | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KnowledgePublishServiceTest.java:75-79`（PENDING 修订）、`:87-102`、`:158-173`、`:213-243`（`FakeSnapshot`） |
| `IngestRunnerPublishRaceTest` | 用真实 `KnowledgeSnapshotIngest`，mock `fetchPublished()` 返回一条修订（`PENDING` 状态只在 `PublishStateClient` mock 中出现）；若 `SnapshotPort` 签名改变需检查并发用例仍绿 | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/IngestRunnerPublishRaceTest.java:132-136`、`:141-147`、`:185-196` |
| `KnowledgeRevisionTest`（biz-mock） | **`reviewedFeedbackAcceptsRevisionAndPublishes` 在纯 biz-mock 上下文调用 `/publish`（行停在 PENDING）后立刻断言 admin 拉取口包含它**；若在 admin 查询侧过滤 PENDING 会变红。`ingestListOnlyCarriesPublishedAcrossTenants` 断言 DRAFT 不在、已发布在 | `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionTest.java:41-60`、`:100-119`；helper `:186-193` |
| `KnowledgeRevisionPublishStateTest` | 固定 PENDING→EFFECTIVE / FAILED / retry / 409 / 跨租户 404 / 审计；修复不改变这些断言 | `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionPublishStateTest.java:59-96`、`:98-127`、`:130-148`、`:170-180`、`:183-189` |
| `OpsControllerKnowledgePublishTest` | 网关发布入口、409 透传、502 落 FAILED；不直接断言快照内容 | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsControllerKnowledgePublishTest.java:79-96`、`:135-175` |
| `scripts/verify-knowledge-backflow.mjs` | 第 5 步发布后第 6 步直接读 biz-mock admin 口断言包含该修订；若改 admin 端过滤语义需同步 | `scripts/verify-knowledge-backflow.mjs:99-116` |
| `scripts/verify-knowledge-publish.ps1` | 活体发布/失败/重试/快照计数；失败修订 B 在重试前保持 FAILED（`:356`、`:378-380`），重试后转 EFFECTIVE（`:395`）；修复后若在 FAILED 期间触发其他重建，断言链可扩展 | `scripts/verify-knowledge-publish.ps1:245-254`、`:356`、`:378-380`、`:395` |
| B14-SP 契约与 ADR | 措辞为「全部 `PUBLISHED` 修订」；需在实现轮按 D5 决定是否追加 §11 修订行/澄清 | `plans/b14-sp-knowledge-publish.md:48-52`、`:148-152`、`:169`、`:224-232`、`:248`；`docs/adr/0092-knowledge-publish-immediate.md:27-32` |
| 文档真值门禁 | `docs/STATUS.md`、`README.md`、`docs/TUNING_PLAN.md` 的数字由脚本精确比对，测试数变化必须脚本重算 | `scripts/gen_status.py`、`scripts/verify_doc_truth.py:63-137`、`scripts/check_doc_links.py`、`scripts/check_coverage.py`；当前 `docs/STATUS.md:8` 为 **1103 tests / 191 suites**、`README.md:12,45,405,688`、`docs/TUNING_PLAN.md:19,203` |

### 2.7 阻塞与默认降级

| 编号 | 现状 / 阻塞 | 默认处置（本草案） |
| --- | --- | --- |
| B1 | 远端不可达，`git fetch origin` 失败；任务书提到的 #33 `ed6c6fe`、#34 `0bd08ce` 不在本机对象库，无法确认基线是否已含这两次合并 | 以本地 `origin/main = a403bf2` 实测；冻结前协调方须在可联网环境复核 HEAD，若已前进则重新实测所有 file:line |
| B2 | 发布路径的行在 `snapshot.build()` 时是 `PENDING`，简单按 `EFFECTIVE` 过滤会把在途修订自己丢掉 | **必须**实现显式在途纳入（D3）；若 owner 否决在途入参，则降级为 D1 的备选 B（仅排除 `FAILED`，见 D1-B），否则不得合并 |
| B3 | 当前 admin 投影把所有行的 `publishState` 置 `null`，网关无法从现有响应判断子状态 | 推荐 D1-A：biz-mock 仓储投影补 `publish_state / publish_target_epoch`，不改 admin WHERE 条件；若 owner 禁止改 biz-mock 投影，则改走 D1-B/D3-B（admin 加过滤/参数） |
| B4 | 孤儿 `PENDING` 行没有自动收敛入口：只有 `FAILED` 可 retry（`KnowledgeRevisionService.java:121`），崩溃留下的 `PENDING` 在 UI 停「发布中…」 | 本票只保证它不被任何快照收录（fail-closed）；不新增超时/重试入口，写进 EVIDENCE 边界；若 owner 要收敛，另开票（D2 候选 C） |
| B5 | 若 `FAILED` 修订在修复前已被某一纪元收录（或当前纪元已含其块），代码修复不会回删旧纪元/当前纪元已有块 | 不自动清理索引数据；下一次任一次成功发布或全量 ingest 推进纪元后自然不可见；EVIDENCE 显式写「不追溯清理」边界 |
| B6 | 若选 D1-B（改 biz-mock admin 查询语法），`KnowledgeRevisionTest:41-60` 与 `scripts/verify-knowledge-backflow.mjs:99-116` 的现有口径会冲突 | 默认选 D1-A 保持 admin 口「列出全部 status=PUBLISHED」语义；选 B 时须同步修订这两处断言/脚本并在契约 §11 留痕，不得静默弱化 |
| B7 | 本机未起活体栈；本草案未跑任何测试 | 证据由实现轮与独立 Verifier 按 §6 亲跑；JVM 用例可覆盖全部判定语义，活体演示为可选增强，不把静态推断写成实测 |
| B8 | 未知 `publishState` 值（未来状态 / 脏数据）如何处置未定 | 默认 fail-closed：非 `null`、非 `EFFECTIVE` 一律跳过并列入 skipped + `log.warn`；不因此中止入库（拉取失败才中止）。若 owner 要严格 fail-fast，见 D2 候选 C |

---

## 3. 方案（推荐契约行为，供 owner 裁决）

> 本节按推荐组合 D1-A + D2-A + D3-A + D4-A 描述；若 owner 选其他候选，对应段落与 Allowed paths 随之收窄/调整。

### 3.1 biz-mock：只补管理端投影字段，不改 status 过滤语义

- `KnowledgeRevisionRepository` 的 native 查询 `select` 增加 `publish_state as "publishState", publish_target_epoch as "publishTargetEpoch"`（`KnowledgeRevisionRepository.java:23-31`），`PublishedRevisionRow` 增对应 getter；`WHERE status = :status` **不动**。
- `KnowledgeRevisionService.toView(PublishedRevisionRow)`（`:273-277`）改为把投影的 `publishState` / `publishTargetEpoch` 填入 `RevisionView`（`publishError` 可不加，或一并投影；最小面只补前两个字段）。
- 结果：`GET /api/admin/knowledge/revisions` 仍返回全部 `status=PUBLISHED` 的行（含 `PENDING`/`FAILED`/`EFFECTIVE`/历史 `NULL`），但每行带真实 `publishState`，使网关可按子状态判定；管理端现有调用方（`KnowledgeRevisionTest`、`scripts/verify-knowledge-backflow.mjs`）语义不破。
- 租户口 `GET /api/knowledge/revisions` 与列表/发布/重试/回报端点零改动。

### 3.2 网关 `KnowledgeRevisionSource`：按 `publishState` 筛选并产出 skipped 清单

- `Revision` record 增加 `String publishState`（连同现有字段；`feedbackId` 保留）；解析 `row.path("publishState").asText(null)`（缺字段/JSON null → `null`）。
- 筛选口径（默认 D2-A）：
  - `publishState == null` → 收录（V15 之前历史行兼容）；
  - `publishState == "EFFECTIVE"` → 收录；
  - `publishState == "PENDING"` / `"FAILED"` → 跳过并记录 `SkippedRevision(id, tenantId, publishState)`；
  - 其他非空值 → 跳过并 `log.warn`（fail-closed），同样列入 skipped。
- 返回结构：建议 `record FetchResult(List<Revision> revisions, List<SkippedRevision> skipped)`（或保留 `fetchPublished()` 并新增 `fetchIngestable()`；无论哪种，调用方与测试必须能断言 skipped，不只在日志里）。
- 拉取失败语义（不可达 / 非 200 / 非数组 / 坏形状）逐字保留，仍抛 `IllegalStateException` 中止入库（ADR 0078 的「不静默缺条款」只约束拉取失败；明确跳过的未生效行是另一类，必须有 skipped 报告）。
- 日志：`log.info("拉取已发布知识修订 {} 条，跳过未生效 {} 条：{}", ...)`（不改「拉取失败即中止」文案）。

### 3.3 `KnowledgeSnapshotIngest`：在途修订显式纳入 + 快照结果报告跳过

- `Snapshot` record 增加 `skippedRevisions`（建议 `List<SkippedRevision>` 或 `List<String> skippedRevisionIds` + `int skippedCount`，实现按最小可断言面选择）；`KnowledgeSnapshotIngest` 日志输出 `文档 N 篇，知识修订 M 条（跳过 K 条：...），规则块 X 块，目标纪元 T`，`IngestRunner.ingestLocked()` 的完成日志同步带出 skipped 数/ids。
- 新增在途入参（D3-A）：`build(long target, KnowledgeRevisionSource.Revision inFlight)`（可保留 `build(long target)` 委托 `build(target, null)` 给全量 ingest）；`KnowledgePublishService.SnapshotPort` 对应改为 `build(long target, KnowledgeRevisionSource.Revision inFlight)`（`KnowledgePublishService.java:185-189`）。
- 合并规则：先取 `fetchResult.revisions()`，再把 `inFlight`（若非 null 且 id 不在列表中）追加；按 id 去重，确保每条修订只切一次、`revisions` 计数唯一。
- 在途修订字段来源：`KnowledgePublishService.runLocked` 的 `PublishStateClient.Revision` 转为 `KnowledgeRevisionSource.Revision`（`feedbackId` 不在切块字段集内，`KnowledgeSnapshotIngest.java:125-130` 只用 id/title/body/intent/domain/scope/tenantId；`feedbackId` 可填空串或从需要处补齐，不扩 HTTP 调用）。**不**为在途修订引入第二条单条写入分支（B14-SP AC6 的「共用同一构建器」保持不变）。
- 全量 ingest（`IngestRunner.java:89-101`）仍调 `build(target, null)`；由于全量 ingest 与发布共用同一把锁（`KnowledgePublishService.LOCK_KEY`），全量 ingest 不会遇到合法在途发布；若遇到残留 `PENDING` / `FAILED` 则一律跳过并报告。
- 回滚逻辑（`:158-166`、`:174-182`）只对本次快照写出的块生效，语义不变；`ruleIds` 仍为实际写入快照的条目的 ruleId。

### 3.4 发布编排 `KnowledgePublishService`

- `runLocked` 调用 `snapshot.build(target, toRevision(revision))`，其中 `revision` 是 `:75` 锁内 `publishState.fetch(revisionId)` 的返回值；成功路径与失败路径的 Epoch/回滚/`markEffective`/`markFailed` 顺序不变。
- 现有 `retry()` 委托 `publish()`（`:125-127`），`retry` 后 biz-mock 状态同样是 `PENDING`，因此同样适用在途纳入。
- 不需要改 `OpsController`（`OpsController.java:205-246`）：发布受理仍在编排之前，编排失败仍返回 502 且行落 `FAILED`。

### 3.5 UI 一致性与运营语义

- 前端 `KnowledgeView.vue` 无需改代码：列表仍从租户口拿 `publishState`，`FAILED` 显示「失败，可重试」并显示 `publishError`，`PENDING` 显示「发布中…」，历史 `null` 显示「已发布」。
- 修复后的语义闭环：
  - `FAILED`：UI 显示失败 + 可重试；其正文**不进入**任何新快照（全量 ingest 或其他修订发布触发），`sourceDoc = rev-<failedId>` 在 target 纪元的 ES/Qdrant 均不存在；被跳过条目在日志/Snapshot/summary 中可见；原 id 重试成功后转 `EFFECTIVE`，从下一次快照开始正常收录。
  - `PENDING`（孤儿）：UI 显示「发布中…」；不会被任何全量 ingest 或别的修订发布收录；本票不解决其无法重试的 UI 死行（B4，另开票）。
  - 历史 `publish_state IS NULL`：UI 显示「已发布」；继续被收录，不因修复消失。
- 旧纪元若有历史误收录块，本票不清理（B5），只保证新纪元正确。

---

## 4. Allowed paths（精确到文件；实现轮只允许这些）

> 除下列路径外不得改动；新增文件只在列出的位置（推荐方案下预期**不新增生产类**，只改现有类 + 测试）。被精确匹配/golden 覆盖的文件单独列在 §4.5，只能按机制同步，不得手改口径。

### 4.1 契约、tracker 与文档

- `plans/b19-sp-issue28.md`（本文件；冻结后只允许按 §11 追加修订记录）
- `.scratch/shoppilot-mvp/issues/<新票号>-b19-sp-issue28.md`（实现开始时新增；票号取当前最大 249 之后的下一个，若被占则顺延，由协调方确认；收尾补 `Status` 与 `## Handoff notes`）
- `.scratch/shoppilot-mvp/README.md`（只允许 frontier / 新票索引行）
- `docs/EVIDENCE.md`（新增 B19-SP 条目：命令、HEAD、读数、证据路径、边界，含 §2.7 B4/B5/B8 的未做说明；不改历史条目）
- `docs/CODE_MAP.md`（只允许 `:42` ingest 行、`:82` 知识反向沉淀行、`:201` 知识修订链测试行同步拉取语义与落点）
- `plans/b14-sp-knowledge-publish.md`（**仅当 D5 裁决为 A 或 B**：只允许在 §11 追加一行修订记录/澄清拉取语义，不得改写既有 AC/结论正文）
- `docs/adr/0092-knowledge-publish-immediate.md`（**仅当 D5 裁决为 A**：只允许追加一段 Clarification 说明「`PUBLISHED` 修订在快照口径指 `EFFECTIVE` 或 V15 前无 `publishState` 的历史行」，不得改 Decision 原文）

### 4.2 biz-mock 主代码（推荐 D1-A 下）

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/KnowledgeRevisionRepository.java`（native 查询 select 增加 `publish_state` / `publish_target_epoch` 投影；`WHERE status = :status` 不动）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java`（仅 `toView(PublishedRevisionRow)` 填充新增投影字段；`publish/retry/markEffective/markFailed/listPublishedAcrossTenants` 逻辑不动）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/KnowledgeRevisionController.java`：**推荐方案下无需改动**；若 D1-B 选 admin 过滤或 D3-B 选 include 参数，才允许在该文件扩展查询参数/语义

> 若 D1 选 B（改 `listPublishedAcrossTenants()` / 查询 WHERE 过滤），`KnowledgeRevisionService.java:191-196` 与 `:274-278`、`KnowledgeRevisionRepository.java:23-31` 允许按裁决改；此时 admin 现有调用方测试/脚本同步见 §4.4 条件项。

### 4.3 gateway 主代码

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSource.java`（`Revision` 增加 `publishState`；筛选与 `FetchResult`/skipped 报告；失败语义不变）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngest.java`（在途入参、去重、skipped 报告与日志；构建/双写/回滚语义不变）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KnowledgePublishService.java`（`SnapshotPort.build` 加在途修订入参并在 `runLocked` 传入锁内已取的 `revision`；锁/纪元/回滚/状态回报语义不变）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/IngestRunner.java`（仅当 `build` 签名或完成日志需同步改动时；不动锁/`target`/`bumpTo` 逻辑）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/PublishStateClient.java`：**推荐方案下无需改动**；若 D3 选 B（额外 HTTP 拉取）则允许只加最小读取方法

> `HybridRetriever`、`QdrantRestClient`、`EsRestClient`、`KbEpoch`、`EmbeddingClient`、`MarkdownChunker`、`OpsController`、前端 `KnowledgeView.vue`/`api.ts` **不改**。

### 4.4 测试（新增/机械同步；不得弱化既有断言）

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSourceTest.java`（新增：EFFECTIVE 收录 / FAILED 跳过 / PENDING 跳过 / 历史缺字段或无 `publishState` 收录 / 未知值 fail-closed 跳过并报告 / skipped 清单断言；既有 5 条断言不减弱）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngestTest.java`（新增：快照只含 EFFECTIVE+legacy+在途、FAILED/PENDING 正文与 ruleId 不在两路、skipped 报告、在途 PENDING 恰好收录一次；既有 4 条不减弱）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KnowledgePublishServiceTest.java`（新增：在途 PENDING 传入 `build`；既有 `FakeSnapshot` 按新 `SnapshotPort` 签名机械适配；既有 9 条断言不减弱）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/IngestRunnerPublishRaceTest.java`（仅当 `Snapshot`/`SnapshotPort` 形状变化导致编译或断言需要机械同步；并发不变量与「发布与 ingest 共用锁」断言不减弱）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionTest.java`（**仅追加**：admin 拉取口返回真实 `publishState`（PENDING/FAILED/EFFECTIVE/历史 NULL）；若 D1-B 改查询过滤则按裁决更新 `reviewedFeedbackAcceptsRevisionAndPublishes`/`ingestListOnlyCarriesPublishedAcrossTenants` 的期望，并在 §11 明确记录；不得减少跨租户/终态/400 断言）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionPublishStateTest.java`（**仅追加**：admin 口能看到 PENDING/FAILED/EFFECTIVE 与对应字段；既有 6 条不减弱）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsControllerKnowledgePublishTest.java`（仅当 `publishState` 响应/接口机械受影响时追加；既有 7 条不减弱）
- **若 D1-B 或 D5 另有裁决**：`scripts/verify-knowledge-backflow.mjs`（仅按裁决同步 admin 拉取口径断言，不改链路步骤）、`scripts/verify-knowledge-publish.ps1`（仅按 D5 选择追加 FAILED 修订在后续快照中缺席的活体检查；不改既有成功/失败/重试路径断言）
- 条件项（仅当 D1 选含新列/新状态方案的替代候选时才会出现，推荐方案不需要）：无新增迁移文件；不得新增表/列。

### 4.5 被精确匹配 / golden 覆盖的文件（只能机制同步）

以下文件被脚本逐字/按计数精确比对，**不可手工改口径或改分母**：

- `docs/STATUS.md`（由 `python scripts/gen_status.py` 重生成；当前 `:8` 为 1103/191）
- `README.md`（`scripts/verify_doc_truth.py` 校验 `:12` badge、`:45` 首屏计数、`:53`/`:405`/`:688` 计数与模块分布；另 `:504` 指标名计数若新增指标须同步）
- `docs/TUNING_PLAN.md`（`verify_doc_truth.py` 校验 `:19`、`:203` 的 `JVM | N tests / M suites` 与 `JVM | N / M 全绿`）
- `scripts/verify_doc_truth.py`、`scripts/gen_status.py`、`scripts/check_doc_links.py`、`scripts/check_coverage.py`（门禁脚本本身，**禁止修改**）
- `frontend-workspace/src/components/KnowledgeView.vue` 与 `shoppilot-gateway/src/main/resources/static/workspace/**`：推荐方案不改前端，静态产物应零字节变化；若实现轮误改前端，必须 `npm run build` 后提交产物并接受 CI 逐字节校验（但不属于本票允许范围）
- `eval/results/knowledge-publish-*`、`eval/results/platform-onboarding-*` 等既有历史证据目录：**禁止移动、重命名或改写**；本票新证据只允许新增 `eval/results/b19-sp-issue28-<stamp>/**`（若执行活体）

---

## 5. Acceptance criteria（编号，可判定）

### AC1 — 拉取筛选语义（`KnowledgeRevisionSource`）
- 假 `HttpServer` 返回同时包含以下行的数组：`EFFECTIVE`、`FAILED`、`PENDING`、缺 `publishState` 字段（或 JSON `null`，代表历史/V15 前行）、未知值（如 `"RETRYING"`）：
  - `fetchResult.revisions()` 只含 `EFFECTIVE` 与历史 `null` 的行，顺序与原响应一致；
  - `fetchResult.skipped()` 明确列出 `FAILED`、`PENDING`、未知值三行的 id 与 `publishState`（未知值附告警日志）；
  - 既有 4 条失败语义（非 200 / 不可达 / 非数组 / 坏形状）继续抛 `IllegalStateException`，message 含原有关键字，且 `ingest` 在**任何写入之前**中止、纪元不动（既有用例不改弱）。
- 新增测试断言：`FETCHED` 行数与跳过数之和等于响应行数（不漏行、不重复）。

### AC2 — `FAILED` / 非在途 `PENDING` 不进入快照与检索（核心缺陷闭环）
- `KnowledgeSnapshotIngest.build(target, null)` 面对 fixture：文件语料 + `EFFECTIVE` 修订 + 历史 `null` 修订 + `FAILED` 修订 + `PENDING` 修订：
  - ES 与 Qdrant 写入的 `ruleId` 集合只含文件语料 + `EFFECTIVE` + 历史修订；`FAILED` 与 `PENDING` 的 `sourceDoc = rev-<id>` 及正文片段不出现在任何 ES 文档或 Qdrant payload 中；
  - `Snapshot.revisions()` 等于实际收录的修订数（不含被跳过）；
  - `Snapshot` 的 skipped 报告列出 `FAILED` 与 `PENDING` 的 id/状态，`IngestRunner` 完成日志包含 skipped 计数/明细；
  - 两路 `kb_epoch = target`、`ruleId` 集合相等（既有双写不变量）。
- `FAILED` 修订的正文即便是可匹配政策句，也不出现在目标纪元检索语料中（用 mock ES/Qdrant 捕获断言，不依赖真栈）。

### AC3 — 发布路径在途修订不被误过滤，且不夹带既有 `FAILED`
- `KnowledgePublishService.publish()`（以及 `retry()`）在 `snapshot.build(target, inFlight)` 时传入锁内 `publishState.fetch(revisionId)` 返回的修订；fixture：来源同时返回另一条历史 `FAILED` 修订：
  - target 快照的 ES/Qdrant 包含在途修订的 ruleId，且只出现一次（去重）；
  - 历史 `FAILED` 修订的 ruleId/正文不在 target 快照；
  - bump、状态回报、回滚、审计调用顺序与次数不变（既有 `KnowledgePublishServiceTest` 全部保持）。
- 全量 `IngestRunner.ingestLocked()` 调用 `build(target, null)`，不夹带 `FAILED`；并发用例 `IngestRunnerPublishRaceTest` 保持绿，仍断言同一把锁与双路纪元一致。

### AC4 — 管理端投影与 UI 一致性
- `GET /api/admin/knowledge/revisions`（内部令牌）仍返回全部 `status=PUBLISHED` 的行（`DRAFT` / `REJECTED` 不在内），且：
  - `PENDING` 行返回 `publishState=PENDING`；`FAILED` 行返回 `FAILED`（`publishTargetEpoch` 至少对非历史行有值）；`EFFECTIVE` 行返回 `EFFECTIVE`；V15 前历史行返回 `publishState=null`；
  - 既有 `KnowledgeRevisionTest` / `KnowledgeRevisionPublishStateTest` 断言不减弱且全绿。
- 租户口 `GET /api/knowledge/revisions` 行为不变；`KnowledgeView.vue` 既有三态测试（`KnowledgeView.test.ts`）保持绿；UI 对 `FAILED` 仍显示「失败，可重试」与 `publishError`，而该修订不在新快照 → 状态与检索一致。
- 若实现轮按 D5 扩展 `scripts/verify-knowledge-publish.ps1`，FAILED 修订在后续成功发布/全量 ingest 的 target 纪元中两路均 0 块，且该修订仍可在列表读到 `FAILED`。

### AC5 — 历史兼容与终态不变
- V15 之前 `publish_state IS NULL` 且 `status=PUBLISHED` 的行被快照收录，计数与正文块可查；
- `DRAFT` / `REJECTED` 仍不进入 admin 列表也不进入快照（既有测试保持）；
- 不改 `status` 枚举、不改 `DRAFT→PUBLISHED|REJECTED` 单向规则、不改 retry 只收 `FAILED` 的语义；
- 不新增 Flyway 迁移、不新增表/列/依赖；`V15` 文件零改动。

### AC6 — 不变量回归
- `git diff` 不触及 `HybridRetriever`、`QdrantRestClient`、`EsRestClient`、`KbEpoch`、缓存类、退款状态机、`WriteClaimGuard`、`judge()`、gold、阈值、分母、覆盖率地板；
- 拉取失败中止入库语义不变（既有 `KnowledgeRevisionSourceTest` 用例全绿）；
- 快照构建仍为「文件语料 + 收录修订」完整快照、两路双写、失败按 target 回滚、发布与 ingest 共用同一构建器与同一把锁；
- 被跳过修订不是入库失败（不抛出、不阻断本纪元）；拉取失败仍是入库失败。

### AC7 — 全量 JVM、文档与前端门禁
- `.\mvnw.cmd -B -ntp verify` 退出 0；测试数只增不减（基线 `docs/STATUS.md:8` = **1103 tests / 191 suites**，实现后总数 > 1103、suite ≥ 191，0 failures / 0 errors / 0 skipped）；
- 定向测试全绿（见 §6）；
- `python scripts/gen_status.py --check`、`python scripts/verify_doc_truth.py`、`python scripts/check_doc_links.py`、`python scripts/check_coverage.py` 全部 exit 0；文档计数由脚本重算，无手改分母；
- 若前端未改：`frontend-workspace` 的 `npm test`/`npm run typecheck` 保持绿、`static/workspace/**` 无改动；
- 若改动 PS 脚本：`pwsh -NoProfile -File scripts/check-ps-syntax.ps1` exit 0。

### AC8 — 证据与交接
- 实现轮在 `docs/EVIDENCE.md` 新增 B19-SP 条目，至少写清：基线 HEAD/工作树、§6 命令读数、新增测试名与断言落点、**未做边界**（不追溯清理旧纪元已收录块 B5；孤儿 `PENDING` 无自动收敛入口 B4；未知状态默认跳过 B8；多实例/活体若未跑照登）；
- 新 tracker 票补齐 `Status` 与 `## Handoff notes`（关键决策、验证落点、三个现场追问）；
- `docs/CODE_MAP.md` 对应行同步「快照只收录 EFFECTIVE + 历史 NULL + 在途修订，跳过 FAILED/孤儿 PENDING 并报告」；
- `git diff --check` 无输出、`git status --short` 仅含 Allowed paths（与本机预置 `mvnw.cmd` 变更区分记录）。

---

## 6. Verification commands

在仓库根执行（PowerShell；基线/卫生在动手前后各跑一次）。定向测试命令沿用 B14-SP 契约的 `-Dsurefire.failIfNoSpecifiedTests=false`（根 reactor 其他模块无同名类）。

```powershell
# 0) 基线与工作区
git rev-parse HEAD
git branch --show-current
git status --short

# 1) 全量 JVM（期望 exit 0；tests > 1103 / suites >= 191，0 failures / 0 errors / 0 skipped）
.\mvnw.cmd -B -ntp verify

# 2) 定向测试（期望 exit 0）
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=KnowledgeRevisionSourceTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=KnowledgeSnapshotIngestTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=KnowledgePublishServiceTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=IngestRunnerPublishRaceTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=KnowledgeRevisionTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=KnowledgeRevisionPublishStateTest test
.\mvnw.cmd -B -ntp -Dsurefire.failIfNoSpecifiedTests=false -Dtest=OpsControllerKnowledgePublishTest test

# 3) 文档真值 / 链接 / 覆盖率（期望 exit 0）
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_doc_links.py
python scripts/check_coverage.py

# 4) 前端（本票推荐不改前端；若未改也需确认既有测试与产物不漂移）
Push-Location frontend-workspace
npm ci --no-fund --no-audit
npm run typecheck
npm test
npm run build
Pop-Location

# 5) PowerShell 语法（仅当改动 scripts/*.ps1 时必跑；期望 exit 0）
pwsh -NoProfile -File scripts/check-ps-syntax.ps1

# 6) 卫生（期望 git diff --check 无输出；status 仅 allowed paths）
git diff --check
git status --short
```

Linux / CI 等价：

```bash
bash ./mvnw -B -ntp verify
python3 scripts/gen_status.py --check
python3 scripts/verify_doc_truth.py
python3 scripts/check_doc_links.py
python3 scripts/check_coverage.py
(cd frontend-workspace && npm run typecheck && npm test && npm run build)
```

可选活体验证（仅在有栈环境、且 D5 确认需要时；缺前置明确跳过并记录，不把未跑写成通过）：

```powershell
# 既有反向沉淀脚本（需 SHOPPILOT_INTERNAL_TOKEN、网关/biz-mock 栈）
node scripts/verify-knowledge-backflow.mjs
# 既有发布演示脚本（需完整栈与 Ollama/ES/Qdrant；见其前置说明）
pwsh -NoProfile -File scripts/verify-knowledge-publish.ps1
```

> 全量 `run-acceptance.ps1` 需要本机 Ollama、容器、浏览器与 `logs/`，仅在本轮验收明确要求活体证据时跑；CI 子集不替代活体验收。

---

## 7. Forbidden（实现轮硬禁面；任一发生即验收失败）

1. 为让结果变绿而跳过、弱化、删除既有测试断言（含 `KnowledgeRevisionSourceTest` 5 条、`KnowledgeSnapshotIngestTest` 4 条、`KnowledgePublishServiceTest` 9 条、`KnowledgeRevisionTest` / `KnowledgeRevisionPublishStateTest` / `IngestRunnerPublishRaceTest` / `OpsControllerKnowledgePublishTest`），或关闭 lint/typecheck/文档/覆盖率门禁。
2. 只按 `status = 'PUBLISHED'` 判定收录，或在过滤时把 V15 之前 `publish_state IS NULL` 的历史行误删。
3. 在发布路径中简单按 `EFFECTIVE` 过滤却**不**把在途 `PENDING` 修订显式纳入它自己的快照（导致刚发布的条款缺失）；或为补在途修订另起单条写入分支、绕开 `KnowledgeSnapshotIngest` / 锁 / target 纪元绑定。
4. 把被跳过的修订静默丢弃：不写日志、不在 `Snapshot`/结果中列出 skipped，或把跳过当正常成功却不留任何可查痕迹。
5. 改变「拉取失败（不可达/非 2xx/坏形状）即中止入库、不推进纪元」语义；或反过来把跳过未生效修订变成入库失败并阻塞其他有效语料。
6. 改 `status` 枚举、把 `FAILED` 回退成 `DRAFT`（或新增状态值）、破坏 `retry` 只收 `FAILED` 与 `DRAFT→PUBLISHED|REJECTED` 单向语义、修改 ADR 0092 的发布三态结论原文。
7. 新增数据库表/列/迁移（V15 文件零改动）、新增生产依赖、改 `publishTargetEpoch` 语义（注意 `markFailed` 也会写入该列，不能把它当生效标记）。
8. 改 `HybridRetriever`、RRF、`kb_epoch` 过滤、缓存键/命中、`KbEpoch`、`OpsController` 路由、前端状态文案或 `knowledge/` 文件语料。
9. 改 gold、阈值、分母、`judge()`、覆盖率地板，或手改 `docs/STATUS.md` / README / `TUNING_PLAN` 计数（必须脚本重算）。
10. 未经 owner 裁决（D1/D2/D3/D4/D5 未定）就改 `KnowledgeRevisionRepository` 的 `WHERE status` 语义、admin 端点过滤语义、`KnowledgeRevisionTest` 既有期望或 `scripts/verify-knowledge-backflow.mjs` 步骤；或静默改写 `plans/b14-sp-knowledge-publish.md` 既有 AC/结论正文。
11. 移动、重命名、删除历史证据目录；提交 `.env`、口令、token、`logs/`、`hs_err_pid*.log`、`replay_pid*.log`、根目录过期快照 `ShopPilot-项目梳理-20260913.md`。
12. 把静态推断写成实测；未跑的命令写成「已验证」；抹掉 B4/B5/B8 等未做边界。

---

## 8. 风险与未达成（实现轮照登）

1. **在途窗口**：修复把发布编排的在途修订由显式入参引入；若调用方漏传（未来新增发布入口未走 `KnowledgePublishService`），该修订会被 `PENDING` 过滤掉。缓解：`KnowledgePublishServiceTest`/`SnapshotIngestTest` 双重断言；代码评审检查 `SnapshotPort.build` 所有调用点。
2. **孤儿 PENDING 不收敛**：崩溃残留的 `PENDING` 行被快照跳过，但 UI 一直「发布中…」且 `retry` 只收 `FAILED`（`KnowledgeRevisionService.java:119-125`）；本票不新增超时转 FAILED 的运维机制，另开票处理。
3. **不追溯清理**：修复前已被某纪元收录的 `FAILED` 修订块仍在旧纪元/当前纪元索引中（若当前纪元尚未推进）；下一次成功发布/全量 ingest 推纪元后不可见；不做自动删除或数据修复，EVIDENCE 记录边界。
4. **未知状态 fail-closed**：任何非 `null`、非 `EFFECTIVE` 的新状态都会被跳过并告警；若未来新增合法发布子状态，须同步更新筛选白名单（本契约以测试钉住未知值行为，避免静默纳入）。
5. **多实例/并发**：发布与全量 ingest 共用 `shoppilot:kb:publish:lock` 的不变量不变；多实例 `KbEpoch` 5 秒窗口与 B14-SP 相同，不在本票扩大验证。
6. **文档与契约漂移**：若 D5 允许改 `plans/b14-sp-knowledge-publish.md`，只追加 §11 修订行/澄清；不追改旧 AC 原文。`docs/EVIDENCE.md` 只增新条目。
7. **活体覆盖**：若实现轮未起栈，FAILED 修订在真实 ES/Qdrant 中缺席仅由 mock 双路捕获断言证明；活体读数（若跑）另存 `eval/results/b19-sp-issue28-<stamp>/`，未跑则明确写「未执行活体」。
8. **基线不确定性**：本地 `origin/main = a403bf2`，无法联网确认 #33/#34 是否已改到相关文件；冻结前须复核，行号漂移按 §11 规则重新实测。

---

## 9. 实施顺序（一次只做一步，每步可验证）

1. **biz-mock 投影**：`KnowledgeRevisionRepository` 查询与 `PublishedRevisionRow` 增加 `publishState` / `publishTargetEpoch`；`KnowledgeRevisionService.toView(PublishedRevisionRow)` 填充字段；在 `KnowledgeRevisionTest` / `KnowledgeRevisionPublishStateTest` 追加管理端口读数断言（PENDING → PENDING、FAILED → FAILED、EFFECTIVE → EFFECTIVE、历史/NULL 兼容）。
2. **网关拉取筛选**：`KnowledgeRevisionSource.Revision` 加 `publishState`，`fetchPublished` 改为返回 `FetchResult`（或等价结构）并在 `KnowledgeRevisionSourceTest` 增加 EFFECTIVE/FAILED/PENDING/缺失/未知用例与 skipped 断言；保持 4 条失败语义用例全绿。
3. **快照结果与日志**：`KnowledgeSnapshotIngest.Snapshot` 增加 skipped 报告，`build` 日志与 `IngestRunner` 完成日志输出 skipped；`KnowledgeSnapshotIngestTest` 增加 FAILED/PENDING 不进入两路、历史 NULL 与 EFFECTIVE 进入、计数断言。
4. **在途纳入**：`KnowledgePublishService.SnapshotPort.build` 加在途修订入参，`runLocked` 传入锁内 `PublishStateClient.Revision`；`KnowledgeSnapshotIngest.build(target, inFlight)` 去重合并；更新 `KnowledgePublishServiceTest.FakeSnapshot` 并新增「在途 PENDING 进快照、历史 FAILED 不进」用例。
5. **发布与 ingest 回归**：跑 `IngestRunnerPublishRaceTest`、`OpsControllerKnowledgePublishTest`、`KnowledgePublishServiceTest`，确认锁/双写/回滚/409/502/审计语义零回退；若 `IngestRunner` 日志/调用需机械调整，只动允许范围。
6. **文档与 tracker**：按 D5 裁决处理 `plans/b14-sp-knowledge-publish.md`（§11 追加）与 `docs/adr/0092`（如需）；更新 `docs/CODE_MAP.md`、`docs/EVIDENCE.md`；新增 tracker 票并补 `Status`/`Handoff notes`；更新 `.scratch/shoppilot-mvp/README.md` frontier。
7. **真值与全量门禁**：`.\mvnw.cmd -B -ntp verify` → `python scripts/gen_status.py`（重生成 STATUS）→ 同步 README/TUNING 计数 → 四个文档门禁 → 前端三件套 → `git diff --check` / `git status --short`；活体按需另跑并把证据落新目录。

---

## 10. Owner 决策问题（5 个，每个 ≥2 候选 + 推荐 + 理由）

### D1 — 修复落点：在哪里过滤非生效修订？

- **A. 网关 ingest 侧筛选（`KnowledgeRevisionSource`）+ biz-mock 仅补投影字段（推荐）**：biz-mock 管理端仍返回全部 `status=PUBLISHED` 行但带上真实 `publishState`；网关拉取源按 `EFFECTIVE` / 历史 `NULL` 收录、跳过 `PENDING`/`FAILED`/未知并产出 skipped 清单；发布路径通过在途入参（D3）保留正在发布的修订。
- **B. biz-mock 管理端查询直接过滤**：在 `KnowledgeRevisionRepository` 的 native SQL 加 `publish_state` 条件（例如只排除 `FAILED`，或只保留 `EFFECTIVE` + `NULL` 并加 `includeId`）；网关不改筛选逻辑。若只排除 `FAILED`，发布中的 `PENDING` 行自然被包含，改动最小；但孤儿 `PENDING` 仍会被后续全量 ingest 收录，且 `KnowledgeRevisionTest:41-60` / `verify-knowledge-backflow.mjs:99-116` 对「发布后立即在 admin 口可见」的既有口径与 `plans/b14-sp-knowledge-publish.md:169`「admin ingest 拉取口语义不变」会被打破（需要 owner 同意改口径/改测试/改脚本）。
- **C. 状态机侧收敛**：`markFailed` 时把 `status` 回退为 `DRAFT` 或新增失败状态值，使 `status=PUBLISHED` 查询天然不含失败行。需改 `KnowledgeRevisionService` 状态机、retry 前置、`KnowledgeView` 展示逻辑与 ADR 0092 的三态口径，改动面与契约冲突最大。
- **D. 纪元绑定/新增生效纪元列**：新增列（如 `effective_epoch`）仅在 `markEffective` 写入，快照按 epoch 过滤；`FAILED`/`PENDING` 无值被排除，仍需为在途修订显式绑定 target。需要 Flyway 迁移（H2/PG 双侧）与 schema 测试扩展，超出缺陷修复最小面。

**推荐 A。** 理由：把「哪些子状态可进入检索语料」的判定放在唯一的语料拉取消费方（网关 ingest 源），与现有「拉取失败即中止」语义同处；admin 端点保持「跨租户只读列全部 status=PUBLISHED」的既有契约，既有 biz-mock 测试与活体脚本不被破坏；同时能覆盖孤儿 `PENDING` 并把跳过项显式报告（issue #28 的两条建议方向都满足）。B 虽更小，但只排除 `FAILED` 时仍留下 `PENDING` 漏洞，若连 `PENDING` 一起排除又必须为发布路径加参数并改写既有断言；C 违反 ADR 0092 状态表；D 引入迁移与 schema 面，和本缺陷的窄修复不匹配。

### D2 — 过滤口径：哪些行进入快照、未知值怎么处理？

- **A. 只收录 `publishState ∈ {NULL, EFFECTIVE}`；跳过 `PENDING` / `FAILED` / 其他非空值（fail-closed，告警 + skipped 报告）（推荐）**：V15 前历史行（`publish_state IS NULL`）继续收录；所有未证明已生效的行都不进入新纪元；未知值按跳过处理并 `log.warn`，不阻断入库。
- **B. 只排除 `FAILED`，保留 `PENDING` 与 `NULL` 作为可收录**：改动最小，发布中的 `PENDING` 自然进入快照；但孤儿 `PENDING` 仍会被全量 ingest 悄悄收录；且若某条 `PENDING` 从未完成编排，未来会被当成已发布内容（与 issue 的信任闭环相悖）。
- **C. 只收录 `EFFECTIVE` 与 `NULL`，遇到未知非空值直接抛错中止入库**：更严格，防止新状态被静默忽略；但一个异常行会让整次发布/全量 ingest 失败（可能阻塞所有政策更新），且与「跳过并报告」的 issue 方向相比运维成本高。
- **D. 只收录 `EFFECTIVE`，不兼容历史 `NULL` 行**：语义最纯；但会把 V15 之前已发布并入语料的历史修订从下一次快照中摘掉，构成数据回退，不可取。

**推荐 A。** 理由：`NULL` 兼容是硬要求（V15 之前行没有失败概念且已入库）；`FAILED` 是 issue 主诉；非在途 `PENDING` 与 `FAILED` 同属「未证明已生效」，应由同一 fail-closed 规则排除并报告；未知值不静默收录但也不宜让单条脏数据拖垮整个入库（C 的代价过高），用告警 + skipped 报告保留可发现性。若 owner 选 B，则 `PENDING` 孤儿风险写进 EVIDENCE 边界；若选 C，需要额外定义失败退出码与运维恢复流程。

### D3 — 发布路径如何把在途修订送入快照？

- **A. `SnapshotPort.build(long target, KnowledgeRevisionSource.Revision inFlight)`：由 `KnowledgePublishService.runLocked` 把锁内 `PublishStateClient.fetch(revisionId)` 已取得的修订作为入参传入，`KnowledgeSnapshotIngest.build` 按 id 去重合并（推荐）**：零额外 HTTP、复用锁内已取正文、全量 ingest 传 `null`，职责清晰；需机械更新 `SnapshotPort` 接口与测试里的 `FakeSnapshot`。
- **B. 管理端加 `includeId`（或 `forPublish`）查询参数**：`KnowledgePublishService`/`KnowledgeSnapshotIngest` 调拉取口时传当前修订 id，biz-mock 返回 `EFFECTIVE` + `NULL` + 指定 id 的 `PENDING` 行；保持网关无额外数据拼装，但改 admin 端点合同，需新增参数校验与测试，并在全量 ingest 与发布两条调用链间传递 id。
- **C. 发布编排在 `markEffective` 前先把行置 `EFFECTIVE`（或临时可收录状态）再构建快照**：省去在途入参；但破坏「双写 + bump 成功后才生效」的状态机语义，失败时需回退状态，且违背「失败不得生效」与契约 §3.3 状态表。

**推荐 A。** 理由：`KnowledgePublishService` 已在锁内持有完整修订对象（`PublishStateClient.java:39-52`、`:75`），传给同一构建器是最短链路；不增加网络调用与端点合同；去重规则显式可测。B 也可行但把「哪些行可收录」的判定拆到 biz-mock 参数上，且需要保护参数滥用（客户端传任意 id 绕过状态过滤）；C 直接破坏 B14-SP 的状态机不变量。

### D4 — 被跳过修订的可观测性做到哪一层？

- **A. 源码日志 + `KnowledgeSnapshotIngest.Snapshot` 结果字段（skipped id/状态/计数）+ `IngestRunner` 完成日志显式打印（推荐）**：不新增指标名、不改监控门禁；JVM 测试可直接断言 `Snapshot` 结果；运维从日志能点名被跳过修订；对应 issue「在报告中显式列出被跳过的修订」。
- **B. 只打日志，不扩展 `Snapshot` 结构**：改动更小；但测试只能断言响应/日志字符串，无法结构化断言 skipped 清单，发布编排也拿不到跳过信息。
- **C. 在 A 之上新增 Prometheus 指标（如 `shoppilot_knowledge_revisions_skipped_total`）或审计事件**：可观测性最好；但新增指标名会改变 `README.md:504` 的指标名计数门禁（83/85 口径）与 `docs/STATUS.md`/`verify_doc_truth.py` 相关登记，新增审计动作需扩展 `AuditActions` 与审计测试，超出缺陷修复最小面，建议另开票。

**推荐 A。** 理由：满足「不静默」且可机器断言，又不触碰指标名/审计动作的文档契约；C 可登记为后续可观测性增强。

### D5 — 文档与契约同步范围：是否改 B14-SP 契约 / ADR 0092？

- **A. 新契约 + `docs/EVIDENCE.md` + `docs/CODE_MAP.md` + 在 `plans/b14-sp-knowledge-publish.md` §11 追加一行「v1.2 澄清拉取口径」+ 在 ADR 0092 追加 Clarification 小节（不改 Decision 原文）（推荐）**：把「`PUBLISHED` 修订在快照口径 = `EFFECTIVE` 或 V15 前无 `publishState` 历史行，另加本发布在途修订」钉在一处可追溯；不动旧 AC/旧 ADR 结论正文，符合仓内「只追加修订/换代指针、不改旧文」的惯例。需把这些文件列入 Allowed paths（§4.1 已列）。
- **B. 新契约 + `docs/EVIDENCE.md` + `docs/CODE_MAP.md`，并在 `plans/b14-sp-knowledge-publish.md` §11 追加一行；不改 ADR 0092**：少动 ADR；但 ADR 0092 Decision 1 仍字面写「全部 PUBLISHED 修订」，未来读者可能再次把 `FAILED` 当成应纳入对象。
- **C. 只写新契约 `plans/b19-sp-issue28.md` 与 `docs/EVIDENCE.md`**：改动最小；但 issue #28 明确建议同步更新 `plans/b14-sp-knowledge-publish.md` 的 AC6/拉取语义与 `docs/EVIDENCE.md` 边界说明，不更新会留下前后口径漂移。
- **D. 另立新 ADR（如 0096）正式覆盖 ADR 0092 的拉取口径**：最正式；但本修复不改变 ADR 0092 的核心决策（发布即生效 = 完整快照重建），只是把「全部 PUBLISHED」的成员口径按 B14-SP 已引入的 `publishState` 收紧，单独立 ADR 偏重，且增加 ADR 计数与 README badge 同步成本。

**推荐 A（若 owner 坚持不动既有 ADR，则退为 B）。** 理由：issue 已明确要求同步 B14-SP 契约的 AC6/拉取语义与 EVIDENCE；用 §11 追加行 + ADR Clarification 既满足可追溯，又不违反「不改结论原文」的仓库规则；C 留漂移，D 过重。

---

## 11. 修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-16 | 草案 v1 | 只读勘察完成：以 `a403bf2` 实测复现链（`status=PUBLISHED` + `publishState=FAILED/PENDING` 被 admin 拉取口与快照构建收录，且发布路径共享构建器会提前夹带）；确认 `REJECTED` 当前不可达；梳理推荐方案（biz-mock 补投影 + 网关拉取筛选 + 在途入参 + skipped 报告）；列出 Allowed paths、AC1–AC8、验证命令、Forbidden、§9 顺序与 D1–D5 决策问题。产品代码零改动、未提交、未开 PR | 任务书 item 217；本机 `git fetch origin` 失败，本地 `origin/main = a403bf2`；票 #28 与 B14-SP 契约/ADR 0092/B17 基线代码 |
| 2026-12-16 | v1.0（冻结） | owner 裁决 D1–D5 全取推荐（A/A/A/A/A，item 217 事件 e3478）；状态行改已冻结；基线经 GitHub API 补验真 origin/main = `0bd08ce`（+PR #33/#34，文件面与本修复无冲突），实现轮开工前 rebase 并复核受影响行号 | owner 书面答复 item 217 |
| 2026-12-16 | v1.0-rebase（行号复核） | 实现轮前移至 `origin/main = 0bd08cee437bec3decf8a9bfd55ab5fab593df02`；复核 #33/#34 变更：`KnowledgeRevisionService` 类注释增 1 行导致其行号 +1，已更新本文件引用；`docs/EVIDENCE.md` 既有行号（975-976）未变，ADR 0078/0079 仅指针措辞更新，无语义冲突 | 实现轮任务书第一步；`git diff a403bf2..0bd08ce` 复核 |

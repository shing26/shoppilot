# B14-SP 契约草案：知识修订发布即生效

> **状态：草案 v1（未冻结）。** 本文件只做只读勘察与契约起草；未改产品代码、未加依赖、未起长驻服务、未跑写数据脚本、未开 PR。
> **基线：** 起草 worktree `HEAD = d83a629e38cbf39061c5dd73fe4a041d82b90a7d`（分支 `shing26/b14-sp`，`git status --short` 为空）。`git fetch origin main` 成功；`origin/main = 5139d3fc797aa84002d01b134aebd43578aa7b0f`（任务书指定的审计基准 2026-12-10）。实测 `git merge-base HEAD origin/main = d83a629`，`git rev-list --left-right --count origin/main...HEAD = 9 0`——**本 worktree 落后 origin/main 9 个提交，HEAD 是 origin/main 的祖先**。审计线索的 `KnowledgeView.vue:152 / :334-336` 实际对应 origin/main 行号；本 HEAD 同类文案在 `:126 / :302-303`。冻结前必须决定实现基线（建议 rebase 到 `5139d3f`，由 Cc 决定；本契约的行号按**当前 HEAD**记录，并在 §2.1 同时给出 origin/main 对照）。
> **冻结前置（硬闸门）：** 本契约要改变的行为被 **ADR 0078 Decision 2 / Non-goals** 与 **ADR 0079 Non-goals** 明确锁定为「不做旁路单条 upsert / 不做进程内发布即生效」，并在 `.scratch/shoppilot-mvp/registered-debt.md:67`、`round44-spec-product-surface.md §3` 登记为「不执行」。仓库 `AGENTS.md` 要求「不得自行修改 ADR 结论；发现冲突先停下来说明矛盾」，`CLAUDE.md`（全局）要求新功能引用 ADR 0030/0031 触发条件。**本草案不自行改写既有 ADR**，把该冲突列为 §11 决策 D1，冻结必须由 Cc / owner 书面裁决。

---

## 0. 一句话

把「知识修订发布」从「只改状态、等离线 ingest」改成**一条端到端纵切**：发布动作在网关内对单条修订做 Qdrant + ES 双写、原子推进 `kb_epoch`、把状态落到「已生效 / 失败可重试」，并同步用户可见文案与文档。一次发布 = 一个纪元 = 买家下一次提问即可引用新条款。本阶段只冻结契约，不实现。

---

## 1. 背景与问题

### 1.1 为什么做（证据均为当前 HEAD 静态复核）

1. **发布只改 biz-mock 状态。** `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java:79-90`：`publish()` 仅把 `status` 从 `DRAFT` 置 `PUBLISHED`、写 `publishedAt`、发 `KNOWLEDGE_REVISION_PUBLISHED` 审计；注释明写「发布后修订在下次 ingest 全量重建时进入检索语料」。
2. **网关发布端点只做转发。** `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java:190-199`：`POST /api/v1/support/ops/knowledge/revisions/{id}/publish` 通过 `guardedBizMock` 转发到 biz-mock `POST /api/knowledge/revisions/{id}/publish`，随后只增 `shoppilot_knowledge_revisions_total{result=published}` 计数；**不触碰 Qdrant / ES / kb_epoch**。
3. **唯一的入库路径是离线 profile 的全量重建。** `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/IngestRunner.java:38-41`（`@Component @Profile("ingest") @Order(100) implements ApplicationRunner`）、`:89-152`：`ingest()` 扫目录全量切分 → 逐块 `es.index`（`:131`）与 `qdrant.upsert`（`:135`、`:141`）→ `kbEpoch.bump()`（`:144`）。运行期 gateway 没有写这两个索引的代码路径。
4. **纪元是精确过滤器，不是版本区间。** `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/HybridRetriever.java:172`（Qdrant `must` 含 `kb_epoch = epoch` 的 `match`）、`:201`（ES `filters.put("kbEpoch", epoch)` → `term`）、`:252-282`（RRF 融合）。`KbEpoch.bump()`（`knowledge/KbEpoch.java:33-39`）是 Redis `INCR`，无 CAS、无锁；任何只推纪元不写索引的操作会让**全部**政策条款不可见——`OpsController.java:535-546` 的 `/ops/epoch/bump` 注释正是这么警告的。
5. **缓存以纪元为键。** `cache/L1Cache.java:37-39`（key 含 `kbEpoch`）、`cache/L2SemanticCache.java:80`（Qdrant filter 含 `kb_epoch`）、`cache/CacheEntry.java:59`（`kbEpoch == expectedEpoch` 才命中）。因此正确发布必须让新纪元成为唯一可见值，旧答案自然失效。
6. **用户可见文案明写「不生效」。** `frontend-workspace/src/components/KnowledgeView.vue:9-10`、`:126`、`:302-303`（当前 HEAD）；origin/main 对应 `:9-10`、`:152`、`:335`。`frontend-workspace/src/App.vue:845`、`:865` 的 `kbNote` 同样写「发布后也要重跑 ingest 才生效」「发布不立即生效」。`CONTEXT.md:286`、`:294`、`docs/CODE_MAP.md:84`、`RUNBOOK.md:47`、ADR 0078/0079、tracker 债务项均记录同一口径。
7. **审计线索第 4 条（发布后提问仍引用旧条款）为静态推断，未实测。** 代码链支持该推断（发布不写索引、检索按旧纪元过滤、缓存按旧纪元命中），但起草阶段**未起栈、未跑买家演示**，不把它写成实测读数。3 分钟演示若按「发布后立刻提问」，会暴露这一缺口——这是本契约要闭掉的产品风险。

### 1.2 任务书审计线索逐条复核结论

| # | 审计线索（任务书原文） | 结论 | 当前 HEAD 实测落点 / 修正 |
| --- | --- | --- | --- |
| 1 | `KnowledgeView.vue:9-10、:152、:334-336` 明写「发布不立即生效，需重跑 ingest」 | **已复核（行号已修正）** | `:9-10` 原样命中；`:152` 对应本 HEAD `:126`；`:334-336` 对应本 HEAD `:302-303`。origin/main（459 行）才是 `:152`、`:335`。文案语义两版一致。另 `App.vue:845/865` 同口径。 |
| 2 | `IngestRunner.java:39` 只在 ingest profile 启动时全量重建；运行期没有写 Qdrant/ES 的路径；gateway 有 `/ops/epoch/bump` | **已复核** | `@Profile("ingest")` 在 `:39`；`ingest()` 在 `:89-152` 全量重建。`OpsController.java:539-546` 有 `/ops/epoch/bump`，但只 `kbEpoch.bump()`，不写索引，注释警告单独推纪元会摘出全部条款。 |
| 3 | `IngestRunner.java:32/135/141`：全量 ingest 同时写 Qdrant 与 ES；`HybridRetriever` 用两路 RRF 并按 kb_epoch 精确过滤 | **已复核（行号部分修正）** | 写 ES 在 `:131`，写 Qdrant 在 `:135`、`:141`；类注释在 `:32`。`HybridRetriever.java:172`、`:201` 精确过滤，`:252` RRF。 |
| 4 | 发布完成后买家提问仍引用旧条款；3 分钟演示「发布后立刻提问」会露馅 | **已复核（静态推断，非实测）** | 代码链闭环支持推断（发布不写索引 / 精确纪元过滤 / 缓存按纪元命中）。起草阶段未起栈，未做 live 复现；演示步骤见 §8，实测值待实现轮与 Verifier 填写。 |

**任务书中的一处落点修正：** 任务书写「ChatController 的 feedback / revision / publish 端点」。实测 `ChatController.java:188-201` 只有 `POST /chat/feedback`；revision / publish / reject 端点在 `OpsController.java:169-210`，biz-mock 端在 `KnowledgeRevisionController.java:34-87`。本契约按实测落点起草。

**其他基线事实：** 仓库根**没有** `CLAUDE.md`（只存在全局 `~/.claude/CLAUDE.md`），**没有** `docs/INDEX.md`（`find . -iname INDEX.md` 零命中）；`plans/` 当前 38 个文件（本契约将是第 39 个）；`docs/adr/*.md` 当前 **90** 个（最高编号 `0091`，编号不连续，新 ADR 拟 `0092`）；`docs/STATUS.md:8` 与 `README.md:12,45,403,686` 当前口径 **935 tests / 157 suites**，模块分布 `13 + 121 + 750 + 51`；`README.md:502` 唯一指标名 **83（三模块）/ 85（四模块）**。

---

## 2. 范围

### 2.1 一条端到端纵切（冻结，不扩）

`工作台点「发布」→ 网关 OpsController → biz-mock 状态 DRAFT→PUBLISHED（保留两道人工门与审计）→ 网关发布编排服务在**同一请求内**取分布式锁 → 单条修订切分/向量化 → Qdrant + ES 双写（目标纪元）→ `kbEpoch` 原子推进 → 修订行落 `EFFECTIVE` 或 `FAILED` → 前端显示「已生效 / 失败可重试」→ 买家下一次提问命中新条款`。

- **双写是硬约束**：任一路缺失，混合检索会缺一路、引用不一致。
- **纪元并发是硬约束**：单条发布与全量 ingest 都按 `current + 1` 推进；必须共用一把**跨进程分布式锁**（复用仓库既有 `RedissonClient`，见 `config/RedissonConfig.java`，不新增依赖），并保证「写块成功 ⇒ 纪元 == 块的 kb_epoch」，绝不出现「chunk 写了、纪元已是 current+2 而不可见」。
- **幂等与重试**：同一修订重复发布返回 409；失败允许原 id 重试；重试复用已记录的 target epoch，若该 epoch 已陈旧则在新 epoch 下重写两路，绝不为同一修订推两次纪元。
- **撤稿/删除**：本轮**不做**物理删除与 `RETRACTED` 状态（见 §2.2 与 §11 D4）；已生效修订是终态，改稿 = 另附一稿。
- **不变量**：引用正文仍是原文精确子串；检索仍是两路 RRF；拒答/FALLBACK/降级语义不变；不碰退款状态机与任何资金动作。

### 2.2 明确不做

- 不改退款/审批/工单状态机、`WriteClaimGuard`、`PENDING_REVIEW` 迁移，不引入任何资金动作。
- 不改 `judge()`、gold、阈值、拒答判据、指标分母、覆盖率地板；不新增生产依赖（含向量库/Embedding 服务）。
- 不做 LLM 起草/润色修订正文（ADR 0039 红线原样保留）；两道人工门（先复核再附稿、显式发布）不取消。
- 不做工作台修订正文编辑器（沿用 round43/44 边界）。
- 不做跨实例发布编排的一致性证明（本机单实例 + JVM 并发用例；多实例 live 列为未核实）。
- 不做撤稿 / 版本链 / 物理删除；已发布修订的 `body` 不就地改写（改稿 = 新修订行）。
- 不新增写端点给买家端；买家侧只读。
- 不改 `knowledge/` 文件语料（B7 内容级禁面）。
- 不静默改写 ADR 0078 / 0079 的结论（见 §11 D1）；不移动/删除历史证据目录；不提交 `.env` 或本机日志。

---

## 3. 现状勘察结论（当前 HEAD，可机器复核）

### 3.1 发布链路现状与最小新增

| 环节 | 现状 | 本轮落点 |
| --- | --- | --- |
| 附稿 | `KnowledgeRevisionService.submit()`（`:56-77`）校验形状、检查 feedback `REVIEWED`、落 `DRAFT`、写审计 | 不动 |
| 发布 | `publish()`（`:79-90`）只翻状态 + 审计；`OpsController:190-199` 只转发 | 保留状态机与审计；**状态翻转后**由网关新编排服务执行双写 + 推纪元 |
| 入库 | `IngestRunner` 离线全量写两路 + bump | 复用同一 `MarkdownChunker` / `EmbeddingClient.embedWarmup` / `RuleChunk` payload 形状；全量 ingest 外层加同一把锁 |
| 检索 | `HybridRetriever` 两路召回 + RRF + 精确 `kb_epoch` | 不改判据；只保证新块的 `kb_epoch = bump()` 返回值 |
| 缓存 | L1 key / L2 payload / `CacheEntry.matches` 全部含 `kb_epoch` | 不改；推纪元即失效（单实例 `bump()` 本地 `cached` 立即更新；其他实例最多 5s `KbEpoch.refresh()` 陈旧窗口——见 §9） |
| 审计 | 已有 `KNOWLEDGE_REVISION_FILED / PUBLISHED / REJECTED`（`AuditActions.java:19-21`） | 新增 `KNOWLEDGE_REVISION_EFFECTIVE`、`KNOWLEDGE_REVISION_PUBLISH_FAILED`（或沿用 PUBLISHED 审计的 `detail` 写结果）——由 D2 定 |

### 3.2 纪元并发的可行方案（必须冻结其一）

现状：`KbEpoch.bump()`（`KbEpoch.java:33-39`）是 `Redis INCR`，`IngestRunner.ingest()` 在 `:101-102` 自行 `current + 1` 且不校验并发（`bumped != target` 只 `log.warn`，`:144-147`）。

**推荐方案（写进契约）：单把 Redisson 可重入锁 + target epoch 绑定。**

1. 锁键固定：`shoppilot:kb:publish:lock`，`tryLock(wait, lease)`；lease 到期前必须完成或显式失败，**不允许租约过期后继续写**（用看门狗或在临界区内检查 `isHeldByCurrentThread()`）。
2. 所有会推纪元的路径都进锁：① `POST .../publish` 编排；② `IngestRunner.ingest()`（把 `:101-102` 的 `current+1` 与 `:144` 的 `bump()` 包进锁；这一步是 allowed path）。
3. 在锁内 `target = kbEpoch.current() + 1`；单条发布写两路时块 payload `kb_epoch = target`；`bumped = kbEpoch.bump()` 必须 `== target`，不等则整笔判 `FAILED`（块已写但纪元不符 → 不可见，不可宣布生效；重试会在新纪元下重写）。
4. 失败回滚：若 Qdrant 成功、ES 失败 → 删除本次写入的 Qdrant 点（`QdrantRestClient.deleteByFilter` 已存在，`:134-145`；按 `source_doc = rev-<id>` + `kb_epoch = target` 过滤）；删除也失败时标 `FAILED` 且记 `rollback_pending`，**绝不 bump**。ES 侧用确定性 `_id`（同 `MarkdownChunker.sha256Hex`）覆盖写，失败即重试或留待原 id 重试。
5. 与全量 ingest 的竞态：锁保证二者串行；全量 ingest 在锁内读 `PUBLISHED` 修订并重写全部块，因此不会丢掉刚发布的单条（它已是 PUBLISHED）。

**被否决方案（记录理由，不实现）：**
- 只靠 `INCR` 的返回值做乐观并发：无法阻止「chunk 写了但别人先 bump 到 current+2」，读侧精确过滤会让本批块永久不可见。
- 按租户/修订分锁：全量 ingest 是全局 bump，无法与分锁组合成不变量。
- 用 `/ops/epoch/bump` 代替编排：它不写索引，会摘出全部政策条款（代码注释已警告）。

### 3.3 用户可见状态与幂等语义（冻结口径）

修订行新增**子状态** `publishState`（与现有 `status` 正交，不推翻 ADR 0078 的 `DRAFT → PUBLISHED | REJECTED` 单向）：

| `status` | `publishState` | 含义 | 前端文案 | 允许动作 |
| --- | --- | --- | --- | --- |
| `DRAFT` | `—` | 草稿 | 待发布 | 发布 / 驳回 |
| `PUBLISHED` | `PENDING` | 发布请求已受理，编排进行中 | 发布中… | 等待 |
| `PUBLISHED` | `EFFECTIVE` | 两路已写、纪元已推进 | 已生效（纪元 N） | 无（终态） |
| `PUBLISHED` | `FAILED` | 写失败或纪元校验失败 | 失败，可重试 | 原 id 重试 |
| `REJECTED` | `—` | 终态 | 已驳回 | 无 |

- **重复发布**：`EFFECTIVE` 再点发布 → 409 `revision.effective`；`PENDING` → 409 `revision.publish.in_progress`；只有 `FAILED` 允许重试。
- **失败重试**：复用原修订 id 与已记录的 `publishTargetEpoch`；若 `publishTargetEpoch < kbEpoch.current() + 1`（已被别的发布推进），在锁内重算 target 并对两路做幂等 upsert，只 bump 一次。
- **撤稿/删除**：本轮不提供接口；`PUBLISHED` 行不物理删除，`body` 不就地改写。若 owner 要撤稿，另开票引入 `RETRACTED` + tombstone 双写删除，必须重审 ADR 0078 与 Allowed paths（§11 D4）。
- **审计**：发布动作（已有 `KNOWLEDGE_REVISION_PUBLISHED`）必须记 reviewer；生效/失败各写一条审计事件（动作名由 D2 定），`objectId = revision id`，`detail` 含 `targetEpoch / kbEpoch / result`。审计写失败不吞掉——按现有 `AuditService` 语义记入并告警，不让「生效但无审计」静默发生。

### 3.4 真值门禁基线（实现后必须由脚本重算，禁止手改分母）

| 项 | 当前 HEAD 实测 | 口径 / 门禁 |
| --- | --- | --- |
| JVM tests / suites | **935 / 157** | `docs/STATUS.md:8`；`README.md:12,45,403,686`；`scripts/verify_doc_truth.py:69-117` |
| 模块分布 | tool-api 13 + biz-mock 121 + gateway 750 + ticket 51 = 935 | `README.md:403,686` |
| ADR 文件数 | **90** | `docs/adr/*.md`；`README.md:45` badge；新增 ADR 则 91 |
| 唯一 `shoppilot_*` 指标名 | **83（三模块）/ 85（四模块）** | `README.md:502`；`scripts/verify_doc_truth.py:119-129`。新增指标名必须重算 |
| 覆盖率 LINE 地板 | gateway 54.0 / biz-mock 76.0 / tool-api 40.0 / ticket 68.0 | `scripts/check_coverage.py:28-35`，不得下调 |
| 前端产物 | 逐字节校验 + 未跟踪产物为红 | `.github/workflows/ci-subset.yml:208-231` |
| `plans/` 文件数 | 38 → 39（本契约） | 非门禁，仅记账 |

---

## 4. Allowed paths（精确到文件 / 目录）

> 除下列路径外不得改动。新增文件只在列出的位置；不得顺手重构、不得改无关测试、不得改 gold/阈值/分母。

### 4.1 契约、脚本与 tracker

- `plans/b14-sp-knowledge-publish.md`（本文件）
- `.scratch/shoppilot-mvp/issues/247-b14-sp-knowledge-publish.md`（实现开始时新增；收尾补 `Status` 与 `## Handoff notes`；issue 号取当前最大 246 的下一个，若期间被占则顺延并由 Cc 记录）
- `.scratch/shoppilot-mvp/README.md`（只允许 B14-SP frontier / ticket 索引行）
- `scripts/verify-knowledge-publish.ps1`（新增；3 分钟演示脚本，含失败/降级路径）

### 4.2 gateway 主代码

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java`（仅 knowledge publish 端点：在 biz-mock 状态翻转成功后调用编排服务；保留既有 `guardedBizMock` 鉴权与双准入线；`epoch/bump` 与 `cache/flush` 一字不动）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KnowledgePublishService.java`（新增：锁 + 单条切分/向量化 + 双写 + 纪元校验 + 回滚 + 状态回报）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/PublishStateClient.java`（新增：读写 biz-mock 发布子状态；若可在 `KnowledgeRevisionSource` 内承载则不新增，由实现按最小面选择，但不得新增第二个客户端实现）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/IngestRunner.java`（仅在 `ingest()` 外层包同一把 `shoppilot:kb:publish:lock`；`current+1` 与 `bump()` 不变量校验；其余逻辑不动）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KbEpoch.java`（只加「带期望值的推进」辅助方法，保留 `bump()` 与 `refresh()` 语义；不得改 5 秒本地刷新策略）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/EsRestClient.java`（只加按 `ruleId` 集合删除的补偿方法；不改检索/映射）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSource.java`（仅当发布子状态需要进入拉取判定时改；不改「拉取失败即中止」语义）

> `RedissonClient`、`EmbeddingClient`、`QdrantRestClient`、`MarkdownChunker`、`HybridRetriever`、`CacheService` **复用现成实现，不改**。

### 4.3 gateway 测试

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KnowledgePublishServiceTest.java`（新增：双写、纪元并发、回滚、幂等、失败路径）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/IngestRunnerPublishRaceTest.java`（新增：全量 ingest 与单条发布争锁，断言无 `chunk 写了不可见`）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/OpsControllerKnowledgePublishTest.java`（新增：409 语义、鉴权矩阵、审计）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KbEpochTest.java`（若存在则只加断言；不存在则新增同名测试，仅测新辅助方法）

### 4.4 biz-mock 主代码

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/KnowledgeRevision.java`（新增 `publishState` / `publishTargetEpoch` / `publishError` 列映射；不动现有列与状态字段）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java`（publish 转 `PENDING`；新增 retry / markEffective / markFailed；保留 `transition()` 的 `DRAFT` 前置与 `ownedRevision()` 归属检查）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/KnowledgeRevisionController.java`（publish 409 分支；新增 `POST /api/knowledge/revisions/{id}/retry`；列表返回新字段；admin ingest 拉取口语义不变）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/tenant/TenantContextHolder.java`（**仅当**新增状态写入口需要显式归属取值时改；否则不动）
- `shoppilot-biz-mock/src/main/resources/db/migration/V14__knowledge_publish_state.sql`（新增；只 `ALTER TABLE knowledge_revisions ADD ...`，不新建表）
- `shoppilot-biz-mock/src/main/resources/db/migration-postgresql/V14__knowledge_publish_state.sql`（新增；与 H2 侧等价）

> `shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java` 只允许在 D2 决定新增独立审计动作时加常量；若复用 PUBLISHED 的 detail 则**不改**，指标名计数维持 83/85。

### 4.5 biz-mock 测试

- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionTest.java`（扩展，不减弱既有断言）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeRevisionPublishStateTest.java`（新增：PENDING/EFFECTIVE/FAILED 转移、重复发布 409、重试、跨租户 404）

### 4.6 前端

- `frontend-workspace/src/components/KnowledgeView.vue`（五步文案与已发布卡：`发布中 / 已生效（纪元 N）/ 失败可重试`；删除「需重跑 ingest」提示）
- `frontend-workspace/src/components/KnowledgeView.test.ts`（同步断言，不减弱）
- `frontend-workspace/src/App.vue`（`kbNote` 两处文案：`845`、`865`）
- `frontend-workspace/src/api.ts` 与 `frontend-workspace/src/types.ts`（`KnowledgeRevision` 增加 `publishState / publishTargetEpoch / publishError`；不新增请求库）
- `frontend-workspace/src/components/RevisionConfirmDialog.vue`（**仅当实现基线 rebase 到 origin/main**：该新增确认弹窗在 origin/main 含发布文案，须同步；本 HEAD 无此文件，不创建）
- `shoppilot-gateway/src/main/resources/static/workspace/**`（由 `npm run build` 重新生成并提交；CI 逐字节校验）

### 4.7 真值门禁与文档（只允许数字 / 状态 / 落点同步）

- `docs/STATUS.md`（`python scripts/gen_status.py` 生成，不手改）
- `README.md`（只允许：JVM Tests badge、`README.md:45` 首屏计数表、`README.md:403` CI 段条数与模块分布、`README.md:686` 复现段等式、`README.md:502` 唯一指标名计数与一句新增说明）
- `docs/TUNING_PLAN.md`（只允许 `935/157` 等计数行）
- `docs/CODE_MAP.md`（`知识飞轮产品面` 行 `:84` 换代：发布即生效的落点、锁与纪元不变量）
- `docs/EVIDENCE.md`（新增一条：命令、HEAD、读数、证据路径、边界；保留历史条目）
- `RUNBOOK.md`（`:47` 起栈/排障文案：发布不再需要重跑 ingest；`/ops/epoch/bump` 警告保留）
- `CONTEXT.md`（**只改 `知识飞轮` 词条 `:286/294` 的两句换代说明，增词不改旧词**；若 Cc 判定属于「改术语」则改走 §11 D1，由 owner 裁决后才允许）
- `docs/adr/0092-knowledge-publish-immediate.md`（**新增**；按 B7 换代惯例在本 ADR 记录覆盖 0078/0079 的依据；既有 ADR 原文不动，**最多**在 0078/0079 顶部加一行「superseded by 0092」指针，且仅在 D1 获批后）

### 4.8 生成的证据目录

- `eval/results/knowledge-publish-<stamp>/**`（脚本 live 产物）与 `eval/results/knowledge-publish-verify-<stamp>/**`（Verifier 证据包）：只新增目录，不覆盖或改写任何既有证据目录。

> **不存在** `docs/INDEX.md`、根 `CLAUDE.md`、`openapi` 快照、`repo-map` 文件，因此不列入 Allowed paths，不得为「对齐」新建。

---

## 5. Acceptance criteria（可判定）

**AC1 — 发布即生效（端到端）**
- 在干净栈发布一条 `DRAFT` 修订后，`GET /api/knowledge/revisions` 显示该行 `status=PUBLISHED` 且 `publishState=EFFECTIVE`。
- 发布前后的纪元读数相差恰好 1（读法：发布审计 `KNOWLEDGE_REVISION_EFFECTIVE` 的 `detail.targetEpoch` 与 `detail.kbEpoch`，或由新块 payload 反推；**仓库当前没有 `GET /ops/epoch` 端点**，`scripts/verify-knowledge-backflow.mjs:6` 的同类写法只是注释，不得据此实现）；新块在 Qdrant 与 ES 两侧的 `kb_epoch` 都等于发布后的 `kbEpoch.current()`。
- 用发布条款中的一句原文提问，买家回答的引用 `text` 包含该句；**重复提问**（命中 L1/L2 旧缓存的路径）也不再出现旧条款。

**AC2 — 双写完整性**
- 对同一修订的 `ruleId` 集合：`qdrant.count(ruleCollection, filter{kb_epoch=target, source_doc=rev-<id>}) > 0`，且 ES 同 `ruleId` 同 `kbEpoch` 的 `_source` 可查；两路 `ruleId` 集合相等。
- 人为让 ES 侧失败（测试 seam）时：Qdrant 中本次写入的点被删除（回滚成功），`kbEpoch` 不变，状态 `FAILED`，前端显示「失败，可重试」。
- 人为让 Qdrant 侧失败时：两路均无本次新块，`kbEpoch` 不变，`FAILED`。

**AC3 — 纪元并发与可见性不变量**
- JVM 并发用例：单条发布与 `IngestRunner.ingest()` 同时启动 N 轮，断言任一 `EFFECTIVE` 修订满足「其块的 `kb_epoch == kbEpoch.current()` 时该块可见」，且不存在「块已写、纪元已越过 target 两次而块不可见」。
- `bumped != target` 时不得标记 `EFFECTIVE`、不得写 `KNOWLEDGE_REVISION_EFFECTIVE`，必须 `FAILED` 并可重试。
- 全量 ingest 与单条发布共用同一把 `shoppilot:kb:publish:lock`（代码断言 + 测试断言）。

**AC4 — 幂等、重试、撤稿语义**
- 同一修订第二次发布：`409 revision.effective`（`EFFECTIVE`）或 `409 revision.publish.in_progress`（`PENDING`），且不产生第二次 bump。
- `FAILED` 后原 id 重试：成功则恰好一次 bump，状态 `EFFECTIVE`；若期间纪元已被其他发布推进，重试在新纪元下重写两路并只 bump 一次。
- 不存在物理删除接口；`body` 未被就地改写；`REJECTED` 仍是终态。

**AC5 — 用户可见状态与鉴权**
- 前端三态文案分别出现：`发布中…` / `已生效（纪元 N）` / `失败，可重试`；旧文案「需重跑 ingest」「发布不立即生效」在 allowed paths 内零残留（`grep` 断言）。
- `POST /ops/knowledge/revisions/{id}/publish|retry`：ADMIN/坐席账号 2xx；AGENT 越权按既有 `OpsAuthorizationInterceptor` / `staff()` 口径拒绝； buyers 无入口；仅 `X-Ops-Token` 沿用既有双准入线，不放宽。
- 每次 publish / retry 落审计：`objectId = revision id`，`detail` 含 target epoch 与 result。

**AC6 — 不变量回归**
- `git diff` 不含退款状态迁移、`WriteClaimGuard.classify`、gold、阈值、`judge()`、覆盖率地板的改动。
- 引用正文仍是原文精确子串：新增测试断言「返回的 `Retrieved.text` 是修订 body 的精确子串」。
- `HybridRetriever.rrf` 与两路 `kb_epoch` 过滤的源码零改动；`Result.unavailable` / FALLBACK / 降级语义零改动。
- 全量 ingest 仍能从文件语料 + 全部 `PUBLISHED` 修订重建（既有 `KnowledgeRevisionSourceTest` 与 `KnowledgeConsistencyTest` 不减弱）。

**AC7 — 全量 JVM 只增不减**
- `.\mvnw.cmd -B -ntp verify` 退出 0；测试数 **> 935**、suite 数 **≥ 157**；0 failures / 0 errors / 0 skipped。
- 新增测试至少覆盖：双写一致、ES/Qdrant 单路失败回滚、纪元争锁、重复发布 409、失败重试、跨租户 404、审计落点、精确子串。

**AC8 — 前端与产物**
- `npm run typecheck`、`npm test`、`npm run build` 全绿；`static/workspace/**` 重新生成并提交；`git status --short` 无未跟踪构建产物。

**AC9 — 真值门禁**
- `python scripts/gen_status.py --check`、`python scripts/verify_doc_truth.py`、`python scripts/check_doc_links.py`、`python scripts/check_coverage.py` 退出 0；文档数字由脚本重算，无手改分母。

**AC10 — 演示脚本一条命令可复现**
- `pwsh -NoProfile -File scripts/verify-knowledge-publish.ps1` 退出 0；3 分钟内完成 §8 步骤并输出 JSON/MD 证据到新目录。
- 含一条失败/降级路径：ES 不可用时发布 `FAILED`、纪元不变、前端显示可重试；恢复后原 id 重试成功。
- 脚本不依赖真模型/Ollama 作为唯一判据（可用测试 seam / 已有 Mock）；缺口令时按既有脚本口径 exit 2 并点名变量。

---

## 6. Verification commands

在仓库根执行（PowerShell；`HEAD`/`status` 在动手前与提交前各跑一次）：

```powershell
# 0) 基线与工作区
git rev-parse HEAD
git branch --show-current
git status --short

# 1) 全量 JVM（期望 exit 0，tests > 935 / suites >= 157）
.\mvnw.cmd -B -ntp verify

# 2) 定向测试（期望 exit 0）
.\mvnw.cmd -B -ntp -Dtest=KnowledgePublishServiceTest test
.\mvnw.cmd -B -ntp -Dtest=IngestRunnerPublishRaceTest test
.\mvnw.cmd -B -ntp -Dtest=KnowledgeRevisionPublishStateTest test
.\mvnw.cmd -B -ntp -Dtest=OpsControllerKnowledgePublishTest test

# 3) 文档真值 / 链接 / 覆盖率（期望 exit 0）
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_doc_links.py
python scripts/check_coverage.py

# 4) 前端（期望 exit 0）
Push-Location frontend-workspace
npm ci --no-fund --no-audit
npm run typecheck
npm test
npm run build
Pop-Location

# 5) PowerShell 语法（期望 exit 0）
pwsh -NoProfile -File scripts/check-ps-syntax.ps1

# 6) 演示脚本（栈已起；期望 exit 0）
pwsh -NoProfile -File scripts/verify-knowledge-publish.ps1

# 7) 卫生（期望 git diff --check 无输出；status 仅 allowed paths）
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

> 全量 `run-acceptance.ps1` 需要 Ollama、容器、浏览器与 `logs/`，仅在本轮验收明确要求活体证据时跑；CI 子集不替代活体验收。

---

## 7. Forbidden（任一发生即验收失败）

1. 改退款状态机、审批流、`WriteClaimGuard`、资金动作语义或任何 gold / 阈值 / 分母 / 既有断言。
2. 为让结果变绿而跳过、弱化、删除测试，或关闭 lint / typecheck / 文档门禁。
3. 新增生产依赖（含新的向量库、Embedding 服务、锁服务），或新建数据库**表**（只允许在既有 `knowledge_revisions` 上加列）。
4. 只写 Qdrant 或只写 ES 就宣布生效；或用 `/ops/epoch/bump` 代替双写编排。
5. 在未持有 `shoppilot:kb:publish:lock` 时推进纪元；或在 `bumped != target` 时标记生效。
6. 让同一修订推两次纪元；物理删除已发布修订或就地改写 `body`。
7. 静默吞掉 ES/Qdrant 写失败、回滚失败或审计写失败；把「失败」显示成「已生效」。
8. 静默改写 ADR 0078 / 0079 / 0039 结论，`CONTEXT.md` 术语，或 `docs/STATUS.md` / README 计数（只能脚本重算）。
9. 移动、重命名、删除历史证据目录；提交 `.env`、口令、token、`logs/`、`hs_err_pid*.log`、`replay_pid*.log` 或根目录过期快照。
10. 把「静态推断」写成「实测」；未跑的命令写成「已验证」。
11. 改 `knowledge/` 文件语料，或给买家端新增写接口。

---

## 8. 证据清单与演示脚本

### 8.1 证据清单（实现轮填写，本草案只列结构）

1. 基线：冻结时的 `git rev-parse HEAD`、`git branch --show-current`、`git status --short`。
2. §6 每条命令的完整输出（成功或失败原样），写入 `eval/results/knowledge-publish-<stamp>/commands.log`。
3. 三态截图 / JSON：发布前、发布中、已生效、失败可重试，各带 `revisionId / publishState / kbEpoch / targetEpoch / ruleIds`。
4. 双写读数：两路 `ruleId` 集合与 `kb_epoch` 计数；纪元并发测试输出。
5. 买家提问前后的引用 `text` 原文（含「发布后立刻提问」与「重复提问」两条）。
6. 独立 Verifier 在 `eval/results/knowledge-publish-verify-<stamp>/verdict.md` 的裁定（不采信实现方自评）。

### 8.2 3 分钟演示脚本（`scripts/verify-knowledge-publish.ps1`）

1. **（0:00–0:30）准备**：确认栈起；登录坐席/管理员；从既有引用返回一个反馈并点踩 → 复核完成 → 附一条**人工撰写**的修订稿（正文含一句可辨识的新条款，如「本店 X 情形按 48 小时受理」）。记录 `revisionId` 与发布前 `kbEpoch`。
2. **（0:30–1:10）发布成功路径**：工作台点「发布」；断言 UI 出现「发布中…」→「已生效（纪元 N）」；读两路确认新块 `kb_epoch = N`；纪元恰好 +1。
3. **（1:10–1:50）买家立刻提问**：用新条款原文提问；断言引用 `text` 含新句；**再问一次**（走缓存路径）仍含新句。打印两次回答的引用原文。
4. **（1:50–2:30）失败 / 降级路径**：以测试 seam 让 ES 写失败，发布另一条修订；断言 UI「失败，可重试」、`kbEpoch` 不变、Qdrant 新块已回滚；恢复 seam 后原 id 重试成功，纪元 +1。未起 seam 时脚本须**显式跳过并标注**，不得假装跑过。
5. **（2:30–3:00）幂等与审计**：重复发布已生效修订 → 409；打印审计事件 `KNOWLEDGE_REVISION_PUBLISHED / *_EFFECTIVE / *_FAILED` 各一条与 `shoppilot_knowledge_revisions_total` 增量；输出 `eval/results/knowledge-publish-<stamp>/summary.json`。

---

## 9. 风险与边界

1. **ADR 冲突未裁决（最大风险）**：ADR 0078/0079 与 registered-debt 明确否决「旁路单条 upsert / 进程内发布即生效」。冻结前必须由 Cc / owner 裁决 D1；未裁决则本契约不得进入实现。
2. **基线落后 9 个提交**：本 HEAD 是 origin/main 的祖先；origin/main 新增 `RevisionConfirmDialog.vue` 与 `KnowledgeView` 确认弹窗（行号因此从 `:126/:302` 变 `:152/:335`）。冻结前需决定 rebase 与否；实现 Allowed paths 已覆盖该文件（条件项）。
3. **多实例 `KbEpoch` 5 秒陈旧窗口**：`KbEpoch.refresh()` `@Scheduled(fixedDelay=5000)`；发布 JVM 本地 `cached` 立即更新，其他实例最多 5 秒后看到新纪元。单实例演示不受影响；多实例 live 未核实，写入 EVIDENCE 边界。
4. **embedding 时延进入 HTTP 请求**：单条修订切块数通常 1–3，但 `EmbeddingClient.embedWarmup` 走本地模型；若模型不可用会失败并落 `FAILED`（不静默降级）。演示可用已有 Mock/测试 seam；真模型时延未测。
5. **回滚的残留窗口**：ES 成功、Qdrant 删除失败时留 `rollback_pending`；块处于新纪元且不可见，但占用存储。需运维介入清理，本轮不做自动 GC。
6. **全量 ingest 仍耗时 ~32 秒**（票 187 历史读数，非本轮实测）：锁 lease 必须覆盖该时长；lease 过期处理是并发测试的重点。
7. **文档计数会变**：新增测试改变 935/157；新增审计动作常量改变 83/85；新增 ADR 改变 90→91。所有门禁数字由脚本重算，禁止手改。
8. **未测量项**：真实并发发布 QPS、跨实例锁竞争、长 body（20k 字）切块上限、撤稿/版本链（本轮不做）。

---

## 10. 需同步的文档 / ADR 清单（只列允许改的）

| 文件 | 改动性质 | 触发条件 |
| --- | --- | --- |
| `CONTEXT.md`（知识飞轮词条 `:286/:294`） | 换代说明，增词不改旧词 | 始终；若被视为改术语则走 D1 |
| `docs/CODE_MAP.md`（`:84`） | 落点换代：发布即生效 + 锁/纪元不变量 | 始终 |
| `docs/EVIDENCE.md` | 新增证据条目 | 实现 + 验证后 |
| `RUNBOOK.md`（`:47`） | 排障文案换代，`/ops/epoch/bump` 警告保留 | 始终 |
| `docs/STATUS.md` | `gen_status.py` 重生成 | 测试数变化后 |
| `README.md`（`:12/:45/:403/:502/:686`） | 计数 / 指标名说明同步 | 测试数或指标名变化后 |
| `docs/TUNING_PLAN.md` | 计数行同步 | 测试数变化后 |
| `docs/adr/0092-knowledge-publish-immediate.md` | **新增 ADR**：覆盖 0078/0079 的依据与边界 | D1 获批后 |
| `docs/adr/0078-*.md` / `0079-*.md` | **仅**顶部加「superseded by 0092」指针（不改结论原文） | D1 获批后；否则一律不动 |
| `.scratch/shoppilot-mvp/README.md` + `issues/247-*` | frontier 与收口记录 | 实现开始时 |

---

## 11. 冻结决策（待 Cc / owner 书面裁决；本草案不自行选定）

- **D1（必须先决）— ADR 冲突怎么裁决？** 推荐：按 ADR 0033 先例登记为**所有者政策覆盖**，新增 ADR 0092 明确覆盖 ADR 0078 Decision 2 / Non-goals 与 ADR 0079 Non-goals；0078/0079 原文不动，只加换代指针；同步 registered-debt 与 round44 spec 的「不执行」行。备选：若 owner 认为触发线未到，本票**只登记不执行**，契约封存。未裁决前不得冻结。
- **D2 — 审计动作命名**：推荐新增 `KNOWLEDGE_REVISION_EFFECTIVE` 与 `KNOWLEDGE_REVISION_PUBLISH_FAILED`（指标名计数不变，审计更强）；备选：复用 `KNOWLEDGE_REVISION_PUBLISHED` 的 `detail` 写结果（计数零变）。两者都满足 AC5。
- **D3 — 实现基线**：推荐 rebase 到 `origin/main 5139d3f`（审计线索行号与最新前端一致）；备选保持本 HEAD `d83a629`（需单独同步 `RevisionConfirmDialog.vue` 不存在带来的差异）。
- **D4 — 撤稿/删除语义**：推荐本轮不做（终态 + 改稿新行），写进 EVIDENCE 边界；若 owner 要求 `RETRACTED` + tombstone，需重审 Allowed paths 与 ADR 0078，另开票。
- **D5 — issue 号**：推荐 `247`（当前 tracker 最大 246）；若期间被占顺延，由 Cc 记录。

---

## 12. 契约修订记录

| 日期 | 版本 | 变更 | 依据 |
| --- | --- | --- | --- |
| 2026-12-13 | 草案 v1 | 只读勘察完成；逐条复核 4 条审计线索（含 2 处行号修正、1 处端点落点修正、1 条标为静态推断）；冻结纵切范围、双写/纪元并发/幂等/状态/审计口径、Allowed paths、AC1-AC10、验证命令、风险与 5 个待决问题 | 本阶段任务书；HEAD `d83a629` 实测；`origin/main 5139d3f` 对照 |

> 冻结后任何口径 / 路径 / AC 变更都必须追加一行，写明原因与影响；不得静默改写。

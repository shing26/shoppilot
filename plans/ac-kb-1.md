# AC-KB-1 冻结契约：Markdown/CSV FAQ 上传、切块预览、发布新纪元与回滚

> **状态：契约已冻结（2026-12-24 HKT）**。依据：Shing 2026-12-24 批准的小改造第二批第二项 AC-KB-1 契约；本文件在实现前提交。
> **基线 HEAD**：`ac60f59819942d553f3ea3d218ba898d4681efbf`（分支 `shing26/ac-kb-1`，即 AC-COPILOT-1 PR #40 合并后的 `origin/main`；基线时 `git status --short` 为空）。
> **独立验收**：实现方不自宣验收通过；最终由新的 Codex 会话（Verifier）亲自重跑全部 Verification commands。PR 正文注明「未合并、未部署，待独立 Verifier 与 Shing 批准」。

## 0. 修订记录（实现期，未改验收判据）

- （待实现期追加；任何验收判据变更须先回报协调方，不自行改写。）

## 1. 目标与非目标

**目标**：坐席在现有知识飞轮页面（`/api/v1/support/ops/knowledge/*`）上传 Markdown 或 CSV 格式的 FAQ → 完整校验并产出切块预览 → 发布为新知识纪元 → 买家下一次提问命中并返回 `citationDetails`（`ruleId/heading/doc`），可按 `ruleId` 回溯到 FAQ 批次/条目/来源与知识纪元 → 回滚该批次后推进新纪元，旧 FAQ 内容不再命中、上一有效状态（文件语料 + 其余生效批次/修订）恢复可检索。

**复用既有设施**：

- 存储复用既有 `knowledge_revisions` 表（不新增表、不新增迁移、不新增依赖）。一个上传批次 = 同一 `tenant_id` 下若干 `knowledge_revisions` 行；`feedback_id` 编码为 `kbup:<batchId>`（`batchId` 内嵌 `md`/`csv` 与清洗后的文件名 slug），既有的多租户判别器、`PUBLISHED`/`DRAFT`/`REJECTED` 单向状态、`publishState` 三列与 ingest 拉取口原样复用。
- 切块复用 `ingest/MarkdownChunker`（`rev-<revisionId>` 作 `sourceDoc`，与既有知识修订切块口径一致，因此预览 `ruleId` 与发布后买家引用的 `ruleId` 相同）。
- 发布/回滚复用 `KnowledgePublishService` 的分布式锁 `shoppilot:kb:publish:lock`、完整快照重建 `KnowledgeSnapshotIngest`、`KbEpoch.bumpTo`、Qdrant+ES 双写与失败按 target 回滚；仅在快照构建器上增加「多个在途修订」重载（既有单条重载与全部不变量保留）。
- 买家检索/引用/缓存路径**零改动**：上传批次生效后就是普通 `PUBLISHED+EFFECTIVE` 修订块，`HybridRetriever` 的租户可见范围、`citationDetails` 与 `kb_epoch` 过滤原样生效。

**非目标**：不改状态机/审批闸/自动回复主链/缓存策略/检索排序；不改 `CONTEXT.md` 术语与既有 ADR 原文；不新增数据库迁移或依赖；不改既有测试断言/阈值/gold/分母；不做撤稿/删除（回滚不删除旧纪元的物理块，只通过新纪元排除内容）；不做文档解析的富格式（仅 Markdown/CSV）；不合并、不部署。

## 2. Allowed paths（精确到文件/目录）

**新增（Gateway）**

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KbUploadParser.java`（严格 UTF-8 解码、Markdown/CSV 解析与校验、切块预览计算）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KbUploadException.java`（`status` + `code` + `message`）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KbUploadClient.java`（网关→biz-mock 批次读写，带内部令牌与租户/操作人头）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KbUploadService.java`（上传/预览/发布/回滚/回溯编排与视图组装）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/KbUploadController.java`（`/api/v1/support/ops/knowledge/uploads/**`，不修改 `OpsController` 构造器）

**最小修改（Gateway，只增不改既有语义）**

- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/KnowledgePublishService.java`：新增 `publishUpload` / `rollbackUpload` 编排与 `BatchSnapshotPort`；既有 `publish` / `retry` 行为与 `SnapshotPort` 接口不变（既有测试不改）。
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/knowledge/PublishStateClient.java`：新增批次读取/生效/失败/回滚回报方法；既有单条方法不变。
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngest.java`：新增 `build(long target, List<Revision> inFlight)` 重载（多在途修订按 id 去重合并、skipped 移除）；既有 `build(target)` / `build(target, Revision)` 委托且语义不变。
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/ingest/KnowledgeRevisionSource.java`：仅把 `ROLLING_BACK` 归入「已知的预期跳过态」以消除误导性未知告警；`EFFECTIVE`/历史 `NULL` 收录与 `PENDING`/`FAILED`/未知 fail-closed 跳过一字不改。

**新增测试（Gateway，均为新文件，不触碰既有测试）**

- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KbUploadParserTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KbUploadServiceTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/knowledge/KnowledgePublishServiceUploadTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/ingest/KnowledgeSnapshotIngestBatchTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/KbUploadControllerTest.java`

**新增（biz-mock）**

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeUploadService.java`（批次创建、租户归属、状态机、审计）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/KnowledgeUploadController.java`（`/api/knowledge/uploads/**`，内部令牌面）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/KnowledgeUploadTest.java`（新文件）

**最小修改（biz-mock）**

- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/repo/KnowledgeRevisionRepository.java`：新增按 `feedback_id` 前缀/等值查询（租户判别器自动生效）。
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/KnowledgeRevisionService.java`：反馈修订列表排除 `kbup:` 批次行；单条 `publish`/`retry`/`reject` 遇批次行返回 409（防止半个批次被单条发布）。既有反馈链行为不变。

**最小修改（tool-api）**

- `shoppilot-tool-api/src/main/java/com/shoppilot/tool/audit/AuditActions.java`：仅新增 `KNOWLEDGE_UPLOAD_CREATED` / `KNOWLEDGE_UPLOAD_EFFECTIVE` / `KNOWLEDGE_UPLOAD_PUBLISH_FAILED` / `KNOWLEDGE_UPLOAD_ROLLED_BACK` / `KNOWLEDGE_UPLOAD_ROLLBACK_FAILED` 常量。

**前端（frontend-workspace）**

- `frontend-workspace/src/api.ts`（新增上传批次类型与 API：上传用原生 `fetch` 发送文件原始字节以保留非 UTF-8 证据；其余用既有 `api()`）
- `frontend-workspace/src/App.vue`（知识视图挂载上传面板与状态/动作；沿用现有 `inFlight`、`kbNote`、`kbError` 口径）
- `frontend-workspace/src/components/KnowledgeUploadPanel.vue`（新组件：文件选择、预览、发布、回滚、错误展示；复用现有视觉 token 与类名风格）
- `frontend-workspace/src/components/KnowledgeUploadPanel.test.ts`（新文件：SSR 断言，不改既有 `KnowledgeView.test.ts` / `App.test.ts`）
- 重建产物 `shoppilot-gateway/src/main/resources/static/workspace/**`（与源码同 commit；由 `npm run build` 生成）

**文档与证据**

- `docs/EVIDENCE.md`（登记新证据目录与边界）
- `docs/CODE_MAP.md`（补齐上传/回滚链路与首改文件）
- `eval/results/ac-kb-1-demo/**`（`run_demo.py`、`report.md`、`demo-evidence.json`、截图/日志）
- 仅机械同步测试计数锚点（脚本生成/比对，不改语义）：`docs/STATUS.md`、`README.md`、`docs/TUNING_PLAN.md`

**明确不在 Allowed paths**

- 既有测试文件（任何修改均禁止；只允许新增测试文件）、`docs/adr/**` 原文、`CONTEXT.md`、`knowledge/*.md` 语料、`db/migration/**` 与 `db/migration-postgresql/**`、`plans/b14-sp-knowledge-publish.md`、`plans/ac-copilot-1.md`、`shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/**`、`cache/**`、`llm/**`、`triage/**`、`ratelimit/**`、`docs/STATUS.md` 的语义性手改、前端既有测试与 `frontend-shared/**`。

## 3. Acceptance criteria

### 3.1 对外接口（网关；全部在 `/api/v1/support/ops/knowledge/uploads` 下）

鉴权沿用 `OpsAuthorizationInterceptor`（AGENT/ADMIN 或有效 `X-Ops-Token`；买家 403 `role.denied`）；租户一律取自 Bearer 令牌解出的 `TenantContext`（不读 query/body/普通头里的租户）。`batchId` 全局唯一且内嵌清洗后的文件名 slug（扩展名决定 `format=md|csv`）；持久化前缀 `kbup:` 仅存于 biz-mock `knowledge_revisions.feedback_id`（≤40 字符）。

1. `POST /knowledge/uploads?fileName=<name>&intent=<optional>&domain=<optional>&title=<optional>`
   - 请求体为文件原始字节（`Content-Type: text/markdown; charset=utf-8` / `text/csv; charset=utf-8` / `application/octet-stream` 均可）。`fileName` 必填；扩展名 `.md`/`.markdown` → Markdown，`.csv` → CSV，其余 400 `kb.upload.format`。
   - **先完成全部校验，再发起任何 biz-mock 写请求**。任何校验失败返回 4xx，`code` 见 3.2，**DB 零新增行、ES/Qdrant 零写入**。
   - Markdown：可选 front matter `---` 块（`title`/`intent`/`domain`/`scope`）；缺省值回退 query 参数 `title`/`intent`/`domain`；`title` 再回退首个一级标题或文件名去扩展名。至少一个非空二级标题小节（`## `），否则 `kb.upload.empty`。`tenant_id` 一律忽略（永不信任客户端）；`scope` 若出现且不是 `SHOP` → 400 `kb.upload.scope_forbidden`。
   - CSV：UTF-8（仅剥离开头 BOM），RFC 4180 引号规则（引号内逗号/换行、`""` 转义）；表头必须严格为 `title,body,intent,domain`（缺列/多列/重复/顺序不符 → `kb.upload.csv_header`）；非法引号 → `kb.upload.csv_quote`；数据行列数不等于 4 或空行 → `kb.upload.csv_row`；无数据行 → `kb.upload.empty`。
   - 每条：`title` 非空 ≤200 字符、`body` 非空 ≤20000 字符；`intent ∈ {POLICY_RETURN,POLICY_SHIPPING,POLICY_PROMO,POLICY_FRESH,POLICY_HOTEL}`；`domain ∈ {ECOMMERCE,HOTEL}`；否则 `kb.upload.entry_invalid`。存储时 `scope` 恒 `SHOP`、`tenant_id` 恒当前租户（请求中的 `scope: PLATFORM` 被忽略/拒绝）。
   - 上限：原始字节 ≤ 1,048,576（1 MiB）、条目 ≤200、切块 ≤500；任一超出 → 413 `kb.upload.too_large`。
   - 成功 200：`UploadBatchView`：`{batchId, sourceName, format:"MD"|"CSV", state:"DRAFT", publishState:null, entryCount, chunkCount, entries:[{id,title,body,intent,domain,scope:"SHOP",status:"DRAFT",publishState:null,publishTargetEpoch:null}], chunks:[{ruleId,doc:"rev-<id>",title,headingPath,text}]}`。`chunks` 由与发布完全相同的 `MarkdownChunker` 计算，`ruleId` 即发布后买家引用中的 `ruleId`。
2. `GET /knowledge/uploads` → 200 当前租户批次摘要数组（新→旧）：`[{batchId,sourceName,format,state,publishState,publishTargetEpoch,publishError,entryCount,createdAt}]`。
3. `GET /knowledge/uploads/{batchId}` → 200 当前租户 `UploadBatchView`（重新计算切块预览，供刷新后继续预览/发布）；不存在或跨租户 → 404（`{"error":"upload.not_found"}`，与不存在不可区分，不产生数据）。
4. `POST /knowledge/uploads/{batchId}/publish` → 仅 `DRAFT` 或 `FAILED`（重试）可发布；成功 200 `{batchId,status:"PUBLISHED",state:"EFFECTIVE",publishState:"EFFECTIVE",targetEpoch,kbEpoch}`，且 `kbEpoch == targetEpoch == 发布前 kbEpoch + 1`。重复/非法：404 不存在或跨租户；409 `upload.publish.in_progress`（PENDING）/`upload.effective`（已生效）/`upload.rolled_back`（已回滚终态）。编排失败 → 502 `downstream_unreachable`，该批次落 `FAILED`（可再次调用 publish 重试，复用原批次），旧纪元内容不受影响。
5. `POST /knowledge/uploads/{batchId}/rollback` → 仅当前租户 `EFFECTIVE` 批次可回滚。成功 200 `{batchId,status:"REJECTED",state:"ROLLED_BACK",publishState:"ROLLED_BACK",targetEpoch,kbEpoch}`，`kbEpoch == targetEpoch == 回滚前 + 1`。不存在或跨租户 404；非 EFFECTIVE 409 `upload.not_effective`。编排失败 → 502 `downstream_unreachable`，批次恢复为 `EFFECTIVE`（写 `publishError`），纪元不变、旧快照仍生效。
6. `GET /knowledge/uploads/trace?ruleId=<ruleId>` → 200 `{ruleId,batchId,sourceName,entryId,doc,title,intent,domain,scope,headingPath,publishTargetEpoch,currentKbEpoch}`：仅当前租户、仅 `EFFECTIVE` 批次、`ruleId` 必须等于该批次某切块重算的 `ruleId`（不可伪造）；否则 404 `kb.upload.trace_not_found`（跨租户/已回滚/未知一律同答，不确认存在）。

### 3.2 错误码语义（网关 `{code,message,traceId}` 信封；下游透传保留 `{error}` 形状）

| HTTP | code | 触发 |
| --- | --- | --- |
| 400 | `kb.upload.empty` | 0 字节 / 仅空白 / 无数据行 / Markdown 无非空 `## ` 小节 |
| 400 | `kb.upload.format` | 缺 `fileName` 或扩展名非 `.md`/`.markdown`/`.csv` |
| 400 | `kb.upload.encoding` | 严格 UTF-8 解码失败（非 UTF-8 字节；不以替换字符静默吞掉） |
| 400 | `kb.upload.csv_header` | CSV 表头缺列/多列/重复/顺序不符 |
| 400 | `kb.upload.csv_quote` | 未闭合引号、未加引号字段中出现引号、闭合引号后紧跟非法字符 |
| 400 | `kb.upload.csv_row` | 数据行列数不等于 4 或空行 |
| 400 | `kb.upload.entry_invalid` | 标题/正文空、超长、intent/domain 非法 |
| 400 | `kb.upload.scope_forbidden` | Markdown front matter 显式 `scope` ≠ `SHOP` |
| 413 | `kb.upload.too_large` | 字节 >1 MiB / 条目 >200 / 切块 >500 |
| 404 | `kb.upload.trace_not_found` | trace 无匹配（含跨租户、已回滚） |
| 404 | `upload.not_found` | biz-mock 批次不存在或跨租户（网关原样透传） |
| 409 | `upload.publish.in_progress` / `upload.effective` / `upload.rolled_back` / `upload.not_effective` | 非法批次状态迁移 |
| 403 | `role.denied` / `ops.disabled` | 非坐席/管理员且无有效运维凭证，或运维面关闭 |
| 502 | `downstream_unreachable` | 快照构建/双写/纪元推进失败（已回滚 target 块；批次 FAILED 或恢复 EFFECTIVE） |

### 3.3 biz-mock 内部接口（内部令牌面，租户取自 `X-Tenant-Id`）

- `POST /api/knowledge/uploads`（`{sourceName,format,entries:[{title,body,intent,domain}]}`）→ 事务内一次性写入全部 `DRAFT` 行；形状非法 400 `{"error": ...}` 且零写入。
- `GET /api/knowledge/uploads`、`GET /api/knowledge/uploads/{batchId}`：仅当前租户；跨租户/未知 404 `{"error":"upload.not_found"}`。
- `POST .../{batchId}/publish`（DRAFT|FAILED → PUBLISHED+PENDING；返回批次视图）；`POST .../effective`（→EFFECTIVE，记 `publishTargetEpoch`）；`POST .../failed`（→FAILED，记 `publishTargetEpoch` 与截断的 `publishError`）。
- `POST .../{batchId}/rollback`（EFFECTIVE → ROLLING_BACK，仍 `status=PUBLISHED` 但发布源跳过）；`POST .../rolled-back`（→REJECTED+ROLLED_BACK，`rejectedAt` 落值）；`POST .../rollback-failed`（ROLLING_BACK → EFFECTIVE，写 `publishError`）。
- `POST .../publish` 与 `.../rollback` 的跨租户/不存在一律 404；非法状态 409 带机器可读 `error` 码。全部批次状态迁移在单事务内对整批行一致生效（要么整批改、要么整批不变）。
- `GET /api/admin/knowledge/revisions`（既有 ingest 拉取口）只在批次 `PUBLISHED+EFFECTIVE` 时包含其行；`DRAFT`/`PENDING`/`FAILED`/`ROLLING_BACK`/`ROLLED_BACK` 均不进入新快照（`ROLLING_BACK` 按已知跳过态显式报告）。

### 3.4 回滚语义

- 回滚**不是**把纪元指针回拨，也不物理删除旧纪元块：先由 biz-mock 把该批次置 `PUBLISHED+ROLLING_BACK`（使 ingest 源 fail-closed 跳过），网关持 `shoppilot:kb:publish:lock` 以 `target = current + 1` 重建完整快照（文件语料 + 其余全部 `EFFECTIVE` 修订，**不含**被回滚批次），Qdrant/ES 双写成功后 `bumpTo(target)`，再落 `REJECTED+ROLLED_BACK` 并写审计。
- 因此回滚后的新纪元内容 = 回滚前一个有效状态（上一纪元的文件语料 + 其余生效批次/修订）；被回滚批次的 `ruleId` 在检索的 `kb_epoch == current` 过滤下不再命中；缓存因 key 含 `kbEpoch` 自然失效。
- 任一步失败：按 `target` 回滚两路写入，批次恢复 `EFFECTIVE`（`publishError` 记录原因），`kbEpoch` 不变，原快照继续服务。

### 3.5 租户隔离断言（测试 + 演示）

- 上传/创建：批次行 `tenant_id` 恒为令牌租户；请求体/查询参数中的 `tenantId`/front matter `tenant_id` 不生效。
- 预览/列表/发布/回滚：T002 访问 T001 的 `batchId` 全部返回 404（`upload.not_found`），且 T001 批次状态/行数不变、无审计/索引副作用；T002 的列表不含 T001 批次。
- 命中回溯：T002 查询 T001 的 `ruleId` 返回 404 `kb.upload.trace_not_found`；T002 买家提问（可见范围 = T002 + 同行业平台）即使问题逐字相同也不得命中 T001 的 `SHOP` 上传块（`HybridRetriever` 租户过滤）；上传块 `scope=SHOP`、`tenant_id=T001`。
- 买家侧（无 ops 权限）访问任何 upload 端点 → 403；响应不含批次内容。
- 已回滚批次：trace 不再返回（404）；买家检索不再命中该批次 `ruleId`。

### 3.6 异常文件与「不落半成品」

- 空文件、超大（>1 MiB）、非 UTF-8、CSV 缺列/多列/错序/非法引号/列数不符、空 FAQ（无数据行/无小节）、坏 intent/domain、超长条目、Markdown `scope` 越权：全部在网关解析阶段被拒绝，**不调用 biz-mock 创建接口**；测试断言 biz-mock 行数不变（或客户端零调用）与 ES/Qdrant 零写入。
- 发布失败：快照构建失败按 target 回滚 Qdrant+ES，批次落 `FAILED`（不进入 ingest 源），重试复用原批次不产生重复行。
- 回滚失败：恢复 `EFFECTIVE` 与旧纪元不变，不出现「DB 已回滚但索引仍命中」或相反的不一致状态。

### 3.7 单元/集成测试与文档门禁

- 新增 JVM 测试覆盖：解析器全部错误码；多在途修订快照合并/去重/跳过；批次发布/回滚编排成功与失败回滚；网关鉴权/透传/413；biz-mock 批次状态机、跨租户 404、单条修订接口拒绝批次行、ingest 拉取口三态投影；租户可见范围不含跨租户上传块。
- 全部既有测试不改动、不跳过、不弱化断言；`.\mvnw.cmd -B -ntp verify` 全绿；前端 `npm ci`/`typecheck`/`build`/`test` 全绿；`static/workspace/**` 与源码同 commit；文档四门禁（`gen_status.py --check`、`verify_doc_truth.py`、`check_doc_links.py`、`check_ps_syntax.ps1`）全绿（计数锚点机械同步）。

### 3.8 端到端演示证据（`eval/results/ac-kb-1-demo/`）

- `run_demo.py` 复用 `eval/results/ac-copilot-1-demo/` 的组织方式，针对本分支独立端口栈运行（不写任何口令/令牌/真实 PII）：
  1. 准备：T001/T002 坐席登录、买家 mock 令牌、读取发布前 `kbEpoch`。
  2. 正常主链：上传 Markdown FAQ（含 front matter 与 `##` 小节）→ 预览切块（含 `ruleId/doc`）→ 发布新纪元（`targetEpoch = before+1`）→ 买家提问命中且 `citationDetails` 含预览的 `ruleId/doc` → `trace?ruleId=` 回溯到批次/条目/来源/纪元 → 再发布第二个 CSV FAQ 批次（验证上一批次仍可用）→ 回滚第二批次 → 新纪元推进，第二批次 `ruleId` 不再被买家引用（旧内容不命中），第一批次（上一有效状态）仍被引用 → 回滚后 trace 第二批次 `ruleId` 404。
  3. 异常文件矩阵（全部 4xx 明确错误码，DB 行数与发布前一致、两路索引块数不因失败上传变化）：空文件、超大、非 UTF-8、CSV 缺列、CSV 非法引号、空 CSV（仅表头）。
  4. 跨租户：T002 对 T001 批次 preview/publish/rollback 均 404 且 T001 状态不变；T002 对 T001 `ruleId` trace 404；T001/T002 买家同问：T002 不命中 T001 上传块；买家 token 访问 uploads 端点 403。
  5. 浏览器截图（工作台知识页）：上传 → 预览切块 → 发布/生效纪元 → 回滚按钮与回滚后状态；若 Playwright/浏览器不可用则如实记 SKIP 与原因，不编造。
- 输出：`report.md`、`demo-evidence.json`、`workspace-*.png`；`docs/EVIDENCE.md` 登记路径、环境、读数和边界（复用或隔离的本机中间件、模型是否参与、未达成项）。

## 4. Verification commands（实现方亲自重跑，Verifier 独立复跑）

```powershell
git rev-parse HEAD
git status --short
git diff --check
.\mvnw.cmd -B -ntp verify
python scripts/check_doc_links.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
cd frontend-workspace; npm ci --no-fund --no-audit; npm run typecheck; npm run build; npm test
git diff --exit-code -- shoppilot-gateway/src/main/resources/static/workspace
```

端到端演示（需本机中间件/网关/模型；缺环境如实记录 SKIP 与原因）：

```powershell
python eval/results/ac-kb-1-demo/run_demo.py --base http://127.0.0.1:18082
```

定向复跑示例（实现期自检用，不替代全量）：

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test -Dtest=KnowledgeUploadTest
.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test -Dtest="KbUpload*Test,KnowledgePublishServiceUploadTest,KnowledgeSnapshotIngestBatchTest"
```

## 5. Forbidden

1. 不新增第三方依赖、不新增/修改数据库迁移（`V*.sql`）、不改 `db/rollback/`；不新增表或列。
2. 不改/删/弱化既有测试、断言、阈值、gold、分母、覆盖率门槛、CI 配置；不跳测试；不关 lint/typecheck。
3. 不改状态机、`max-tool-rounds=4`、审批闸、自动回复/自动发送主链、缓存准入与检索排序；不改 `CONTEXT.md` 术语与既有 ADR 原文。
4. 不信任客户端租户/scope：上传块必须 `SHOP` + 令牌租户；不得让跨租户数据泄漏、不得让回滚后旧块在当前纪元可检索。
5. 不把「回滚」实现为纪元回拨或物理删库/删索引；不编造演示结果/读数；环境缺失按 SKIP 如实登记。
6. 不合并、不部署；证据包呈 Shing，批准并完成独立 Verifier 后才允许合并。
7. 不在无关任务里清理本机目录、本机日志、`target/` 或历史证据目录；不提交 `.env`/日志/过期快照。

## 6. 签收门

证据包（HEAD SHA、`git status --short`、逐条验证命令原始输出、演示报告/截图、异常文件与跨租户用例结果）呈 Shing；批准后再合并。独立 Verifier 由协调者另派新 Codex 会话，实现方不自宣验收通过。

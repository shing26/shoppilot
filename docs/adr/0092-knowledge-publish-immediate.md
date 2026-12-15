# ADR 0092：知识修订发布即生效（覆盖 ADR 0078 Decision 2 / 0079 Non-goals）

Date: 2026-12-13　Status: **Accepted**（所有者 2026-12-13 书面裁决，按 ADR 0033 先例的所有者政策覆盖）

Owner basis: 所有者书面裁决。本 ADR 覆盖 ADR 0078 的 Decision 2（发布稿走语料源扩展、不做旁路单条 upsert）与
Non-goals 中「不做进程内 ingest 触发」，以及 ADR 0079 Non-goals 中同口径条目。
**0078/0079 结论原文一字不动**，只在顶部加 superseded 指针；本 ADR 是本轮产品行为的唯一新依据。

Contract: [plans/b14-sp-knowledge-publish.md](../../plans/b14-sp-knowledge-publish.md)（v1.1；§4.4 迁移
版本已由 V14 修正为 V15，发布改为新纪元完整快照重建）。Ticket: [247-b14-sp-knowledge-publish](../../.scratch/shoppilot-mvp/issues/247-b14-sp-knowledge-publish.md)。

## Context

ADR 0078 把发布稿定为「全量 ingest 的第二语料源」，理由是检索侧按 `kb_epoch` **精确匹配**过滤：
任何纪元推进若不伴随全量重建，旧语料整体不可见。那条判断在「只有离线 ingest 会推纪元」的世界里成立——
当时运行期没有写 Qdrant/ES 的代码路径，发布只是翻 biz-mock 状态，等下一次离线全量重建。
后果是买家可见的断层：工作台显示「已发布」，但买家下一次提问仍引用旧条款，
直到有人手动重跑 ingest。3 分钟演示里「发布后立刻提问」会直接露馅（contract §1.1 静态推断）。

现在需要的不只是「能旁路单条 upsert」，而是一条**端到端不变量**：一次发布 = 一个纪元 = 买家下一次
提问即可引用新条款。这要求发布与全量 ingest 共用同一把跨进程锁，保证「写块成功 ⇒ 纪元 == 块的
kb_epoch」，绝不出现「chunk 写了、纪元已越过 target 而不可见」。旧 ADR 否决的是无锁的旁路 upsert，
本 ADR 用锁 + target epoch 绑定消除了那个否决理由，因此是**有依据的覆盖**，不是推翻事实判断。

## Decision

1. **发布即生效 = 新纪元完整快照重建**：工作台点「发布」→ 网关 OpsController → biz-mock 状态 DRAFT→PUBLISHED
   （保留两道人工门与审计）→ 网关发布编排服务在**同一请求内**取分布式锁 → 调用与全量 ingest 共用的
   `KnowledgeSnapshotIngest` 构建**文件语料 + 全部 PUBLISHED 修订（含刚发布的这条）**的完整快照 →
   Qdrant + ES 双写（目标纪元）→ `kbEpoch` 原子推进 → 修订行落 `EFFECTIVE` 或 `FAILED`。
   v1.0.1 曾只写单条修订；Verifier 实测发布后旧政策引用 5 → 0——精确 `kb_epoch` 过滤把仍停在旧纪元的
   其余语料全部隐藏。owner 2026-12-13 裁决本轮修好再合并，v1.1 因此改为完整快照重建。
2. **单把跨进程锁 + target epoch 绑定**：锁键 `shoppilot:kb:publish:lock`（复用已有 RedissonClient，不新增
   依赖）。单条发布与全量 ingest 都进锁；锁内 `target = kbEpoch.current() + 1`；写块 payload 的
   `kb_epoch = target`；`bumped = kbEpoch.bump()` 必须 `== target`，不等则整笔判 FAILED、不标记生效。
   单条与全量共享同一把锁，二者串行，不会丢掉刚发布的修订。
3. **双写与快照完整性是硬约束**：Qdrant 与 ES 任一路缺失都不得宣布生效；target 纪元必须是完整快照，
   不能只含本次修订。写入中途 ES 或 Qdrant 失败时，按 target 纪元回滚两路（Qdrant `deleteByFilter`
   按整数 `kb_epoch = target`；ES `deleteByRuleIds` 传本次快照全部 ruleId + `kbEpoch = target`），
   回滚也失败则标 `FAILED` 且记 `rollback_pending`，绝不 bump。
4. **子状态与幂等**：`publishState`（PENDING/EFFECTIVE/FAILED）与既有 `status` 正交，不推翻
   DRAFT→PUBLISHED|REJECTED 单向。EFFECTIVE/PENDING 重复发布 409；FAILED 原 id 重试，复用已记录的
   `publishTargetEpoch`，陈旧则在新纪元下重写两路，同一修订只推一次纪元。
5. **两道人工门与正文红线不变**：复核完成才附稿、显式发布；系统不生成、不润色正文（ADR 0039 红线原样
   继承）。已生效是终态；不做撤稿/删除/版本链，`body` 不就地改写，改稿 = 另附一稿（D4）。
6. **审计**：保留 `KNOWLEDGE_REVISION_PUBLISHED`；新增 `KNOWLEDGE_REVISION_EFFECTIVE` /
   `KNOWLEDGE_REVISION_PUBLISH_FAILED` 各一条，`objectId = revision id`、`detail` 含
   `targetEpoch / kbEpoch / result`。审计写失败不吞掉。

## Considered Options

- **维持 ADR 0078：发布后手动重跑 ingest**：否决。买家可见断层未闭合，演示露馅；所有者明确要求发布即生效。
- **无锁旁路单条 upsert + 直接 bump**：否决。无法保证「写块 ⇒ 纪元 == target」，并发下块的
  `kb_epoch` 可能已是 current+2，被精确过滤永久隐藏——这正是 ADR 0078 否决旁路的原因，本 ADR 不重犯。
- **用 `/ops/epoch/bump` 代替编排**：否决。它只推纪元不写索引，会摘出全部政策条款（代码注释已警告）。
- **按租户/修订分锁**：否决。全量 ingest 是全局 bump，无法与分锁组合成不变量。

## Consequences

- 发布在 HTTP 请求内重建完整快照（历史全量 ingest ~32s），embedding 时延进入发布请求；锁 lease 180s
   必须覆盖；大语料/慢模型可能超时，列为残余风险。模型不可用落 FAILED 不静默降级。
- 多实例 `KbEpoch.refresh()` 的 5 秒陈旧窗口照旧：发布 JVM 本地立即更新，其他实例最多 5 秒后看到新纪元；
  多实例 live 未核实，写进 EVIDENCE 边界。
- ES 成功、Qdrant 删除失败时留 `rollback_pending`：块在新纪元但不可见、占存储，需运维清理，本轮不做自动 GC。
- 全量 ingest 仍能从文件语料 + 全部 PUBLISHED 修订重建（`HybridRetriever` RRF 与两路 `kb_epoch` 过滤
  零改动；`Result.unavailable`/FALLBACK/降级语义零改动）。
- `docs/adr/0078-*`、`0079-*` 加 superseded 指针；`registered-debt.md:67` 与 `round44-spec §3` 加覆盖说明，旧文不动。

## Clarification（2026-12-16，B19-SP / GitHub issue #28）

Decision 1 中的「全部 `PUBLISHED` 修订」在快照口径指 `publishState = EFFECTIVE` 或 V15 之前无 `publishState`（`publish_state IS NULL`）的历史行，另加本次发布在途修订；`FAILED`、非在途孤儿 `PENDING` 与未知 `publishState` 一律 fail-closed 跳过并显式报告（日志 + 快照结果的 skipped 清单），拉取失败仍中止入库。本澄清不改本 ADR Decision 原文；实现契约见 `plans/b19-sp-issue28.md`。

# 票 237：检索降级可见性与旧 L1 边界（U8）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0006（写回资格）、0018（向量不可用与降级）、0091（程序范围）
Status: done（2026-11-29 所有者签收；实现提交 `3da732e`；独立 Verifier PASS，P0/P1 无；合并 `5b64d37`）　Claimed by: Codex　Blocked by: 241（已合并 `bc50847`）
契约：[plans/237-u8-retrieval-degraded-visibility.md](../../plans/237-u8-retrieval-degraded-visibility.md)（2026-11-29 冻结）

## What to build

1. 同步 `ChatResponse` 与 SSE `done` 各加只增的 `degraded` 布尔字段；
2. 模型路径把 `HybridRetriever.Result.degraded()` 写进 `AgentResult.degraded`，
   降级出口保持 true、正常缓存命中保持 false；
3. 旧 L1 条目缺 `sourceDocs` 时不回填、不抛异常，`citationDetails.doc`
   为空串；用 JVM 用例和文档钉住这条边界。

## 边界

- 不改写回资格、降级判定、gold、阈值、分母、`judge()`。
- 不回填旧 L1，不延长 TTL。
- `degraded` 保持布尔，只增不改既有字段语义。

## Verify

见契约 AC1–AC6。

## Handoff notes

**开票时事实（2026-11-29）**

- `AgentResult` 已有 `degraded` 布尔，但 `ChatResponse` 与 SSE `done` 都没带；
  调用方只能从 trace 的 `degraded=` 行间接判断（QA N6）。
- `HybridRetriever.Result.degraded` 已用于写回资格与负缓存抑制，
  模型路径构造 `AgentResult` 时当前固定为 false，需要接上。
- `CacheEntry.sourceDocs` 是 2026-10-17 补的；旧条目反序列化为 null，
  `citationDetailsOf` 已折成空串，但无用例钉住。

**实现（2026-11-29，提交 `3da732e`）**

- 同步 `ChatResponse` 与 SSE `done` 各加只增布尔 `degraded`；
  `TurnOrchestrator` 模型路径接 `retrieved.degraded()`，既有降级出口保持 true、
  缓存命中保持 false。
- 旧 L1 边界：`CacheEntryTest` 钉住缺 `sourceDocs` 反序列化为 null；
  `ComposeHandlerCitationTest` 钉住 `doc=""`、`ruleId/heading` 保留；
  不回填、不改 TTL。
- 既有断言只补 `degraded`，未删除/弱化（正常路径 false、降级路径 true、
  SSE null 归一 false）。

**验证与证据**

- 窄测 **42/42**（命令见契约）。
- 全仓 `.\mvnw.cmd -B -ntp verify`：**903 tests / 149 suites /
  0 failures / 0 errors / 0 skipped**；本机产物 `logs/verify-237-round64.log`（不入库）。
- 活体降级栈 `dev,no-ollama`（embedding 指向 `127.0.0.1:59999`）：
  同步 `POST /api/v1/support/chat` 返回 `degraded=true`（Boolean、
  `POLICY_RETURN`、5 条引用、无 `fallbackReason`）；SSE `done` 帧同样
  `degraded=true`。正常路径 false 由 JVM 用例钉住。验证后已停临时栈。
- CI：`ci-subset` run `46188492328` success（合并提交 `5b64d37`）。
- 文档三门禁与 `git diff --check` 在提交前执行；`README.md` / `docs/TUNING_PLAN.md`
  的测试计数换代到 **903/149**（契约修订 1）。根 README 的外部展示行与整文件
  CRLF 改动不属于本票，提交使用基于 HEAD 的干净 blob，只含计数换代。
- **Verifier 首轮 P1（2026-11-29）**：`registered-debt.md` 在签收合并前把 U8
  写成「已关闭 / 合并 `3da732e`」，与分支事实冲突。已改回
  「已实现（提交 `3da732e`），待所有者签收合并」，U8 留在「未达成」节；
  技术读数不变。独立 Verifier 定向复验 **PASS**（P0/P1 无），P1 已关闭。

**边界 / 现场追问**

1. 旧 L1 条目不回填，`citationDetails.doc` 为空串直到 TTL 自然换代；
   当前按 ADR 0018 与票面裁决不做迁移。
2. `degraded` 只表示「检索降级或既有降级出口」，不区分具体原因；
   排障仍需 trace 的 `degraded=` 行。是否要在后续票增加原因枚举？
3. AC6 活体用临时 `no-ollama` 档，未重跑 29 步全量矩阵；
   本轮只证明单条降级路径可见，不证明全矩阵稳定。

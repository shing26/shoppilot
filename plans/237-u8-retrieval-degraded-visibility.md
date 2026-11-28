# 票 237 契约：检索降级可见性与旧 L1 边界（U8）

- Round: 64
- 类型: 响应契约补齐（add-only）+ 旧条目边界登记（U8；ADR 0006 / 0018 / 0091）
- 开票依据: 所有者 2026-11-29 签收票 241 后，按 round64 第二波顺序
  **240 → 238 → 241 → 237 → 239** 领取
- 证据: QA N6——检索降级时响应没有 `degraded` 字段，只有 trace 的
  `degraded=` 读数；修复前写下的 L1 条目没有 `sourceDocs`，
  命中时 `citationDetails.doc` 为空串（内容正确，随 TTL 换代）
- Implementer: 独立分支 `codex/237-u8-retrieval-degraded`
- Verifier: 独立 subagent；命令由 Verifier 亲跑
- 契约修订 1（2026-11-29）：测试数换代需同步 `README.md` 与 `docs/TUNING_PLAN.md`
  的计数；根 README 的外部展示行与整文件 CRLF 改动不属于本票，提交使用
  基于 HEAD 的干净 blob，只含计数换代。
- Blocked by: 241（已合并 `bc50847`）

## 问题

`HybridRetriever.Result.degraded` 表示稠密召回失败（向量服务不可用/超时），
ADR 0006 据此拒绝写回、ADR 0018 据此区分「向量不可用」与「写回资格」。
但该标记目前只进日志和 trace：`ChatResponse` 与 SSE `done` 都不带它，
买家端与验收脚本无法在不读 trace 的情况下判断这一轮是否降级。

另一格是历史数据：`CacheEntry.sourceDocs` 是 2026-10-17 补的，之前写下的
L1 条目没有该字段；`citationDetailsOf` 已把 null 文档折成空串，内容不受影响，
但这条边界没有用例和文档钉住。

## 目标

1. 同步 `ChatResponse` 与 SSE `done` 各加一个 **只增** 的 `degraded` 布尔字段；
2. 值来自 `AgentResult.degraded`：检索降级（`retrieved.degraded()`）与既有
   降级出口都为 true，正常缓存命中/模型路径为 false；
3. 旧 L1 条目缺 `sourceDocs` 时：不抛异常，`citationDetails.doc` 为空串，
   `citations` 与 `citationDetails.ruleId/heading` 不受影响；**不回填旧条目**，
   等 TTL 自然换代，边界写进文档与用例。

## Allowed paths

- `plans/237-u8-retrieval-degraded-visibility.md`
- `.scratch/shoppilot-mvp/issues/237-u8-retrieval-degraded-visibility.md`
- `.scratch/shoppilot-mvp/round64-spec-residual-hardening.md`
- `.scratch/shoppilot-mvp/README.md`
- `.scratch/shoppilot-mvp/registered-debt.md`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/ChatController.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/SseEventSink.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/AgentResult.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/TurnOrchestrator.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/SseEventSinkTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/GatewayMainPathJvmTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/agent/ComposeHandlerCitationTest.java`（新增）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/cache/CacheEntryTest.java`（新增）
- `docs/EVIDENCE.md`
- `docs/STATUS.md`（生成）
- `docs/TUNING_PLAN.md`（仅测试计数换代）
- `README.md`（仅测试计数换代；提交基于 HEAD 的干净 blob，不含外部展示行/CRLF 改动）

若需要改前端消费方或其它模块，先修订本契约的 Allowed paths。

## Acceptance criteria

- **AC1（同步响应可见）**：`POST /api/v1/support/chat` 的 JSON 顶格包含
  `degraded` 布尔字段；正常路径为 `false`，检索降级路径为 `true`。
  字段只增，不改 `citations` / `citationDetails` / `fallbackReason` 的既有语义。
- **AC2（SSE 收尾可见）**：SSE `done` 帧包含 `degraded` 布尔字段，值与同步
  响应同源；空计划仍是 `[]`、`context` 仍是零值对象，不新增 null。
- **AC3（值与降级事实一致）**：模型路径把 `HybridRetriever.Result.degraded()`
  写进 `AgentResult.degraded`；既有降级出口保持 true；缓存命中保持 false。
  用 `GatewayMainPathJvmTest` 的 `Result.unavailable(7L)` 用例断言 true，
  正常检索用例断言 false。
- **AC4（旧 L1 边界）**：反序列化一份**不含 `sourceDocs`** 的旧条目 JSON
  不抛异常；`sourceDocs()` 为 null 时 `citationDetailsOf` 产出空串 `doc`，
  `citations` 与 `heading` 保持原值。不回填旧条目。
- **AC5（只增不破）**：既有 SSE/同步契约测试只允许为新参数补调用与断言，
  不得删除/弱化既有字段断言；前端构建与 vitest 不因多一个字段失败。
- **AC6（回归）**：窄测 + `.\mvnw.cmd -B -ntp verify`；
  文档三门禁；`git diff --check` 与 `git status --short` 干净；
  活体至少证明一条检索降级的响应 `degraded=true`（可用死 embedding 地址
  临时起栈，验证后恢复）。

## Forbidden

- 不改 ADR 0006/0018 的写回资格或降级判定；不把「降级」改成「零命中」。
- 不给旧 L1 条目做回填/迁移；不延长 TTL 掩盖边界。
- 不改 gold、评测分母、阈值、`judge()`、限流或情绪门。
- 不把 `degraded` 做成字符串或嵌套对象；保持布尔，避免破坏只增契约。
- 不在没有降级事实时硬编码 true。

## Verification commands

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test "-Dtest=SseEventSinkTest,CacheEntryTest,ComposeHandlerCitationTest,GatewayMainPathJvmTest" "-Dsurefire.failIfNoSpecifiedTests=false"
.\mvnw.cmd -B -ntp verify

python scripts/verify_doc_truth.py
python scripts/gen_status.py --check
python scripts/check_doc_links.py

git diff --check
git status --short
```

# 契约 — ShopPilot 买家流式回答截断被当完成（P1，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base = main `122bf91`（2026-12-06 核实）。
事实：
- `frontend-buyer/src/api.ts:327-343`：`done` 分支只回填 `answerId/citations/ticketId`，流结束但没收到 `done` 时函数末尾仍 `return { status: 200, ... }`。
- `frontend-buyer/src/lib/chat.ts:107-124` `settleAnswer`：`499` → 已停止；`status !== 200` → 失败；HTTP 200 走到「成功」分支。
- `frontend-buyer/src/components/ChatThread.vue:282`：重试按钮 `v-if="m.stopped || m.failed"`，截断消息两者都不命中。
- `README.md:446`：SSE 契约写明「客户端判定失败的唯一依据是没收到 `done`」。
- 门禁（CI）：两个前端各自 `npm ci && npm run typecheck && npm run build`、产物必须与仓内一致（含未跟踪文件），`npm test`（vitest）。

## Allowed paths
- `frontend-buyer/src/api.ts`
- `frontend-buyer/src/lib/chat.ts`
- `frontend-buyer/src/components/ChatThread.vue`
- `frontend-buyer/src/lib/chat.test.ts`、`frontend-buyer/src/api.test.ts`（只追加断言）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（重新构建的产物）
- `plans/design-s5-sse-done.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 截断判失败**：流读完但没有收到 `done`（且不是 499 主动停止）时，该回答进入失败态（`failed`），不再当成功；失败文案走既有「没有收到完整回答」语义。
- **AC2 主动停止不误伤**：499 仍是「已停止」；历史消息不追溯改判；收到 `done` 的正常回答不受影响。
- **AC3 重试可用**：截断消息出现重试按钮，点击重发同一问题。
- **AC4 测试**：新增测试断言「无 done 的 200 流」→ `settleAnswer` 标记 failed（或 api 返回可判别的非成功状态），并断言 499 与正常 done 两条不变；旧实现上该测试必须红。
- **AC5 门禁全绿**：
  ```
  for app in frontend-workspace frontend-buyer; do (cd $app && npm ci --no-fund --no-audit && npm run typecheck && npm run build && npm test); done
  git diff --exit-code -- shoppilot-gateway/src/main/resources/static/workspace shoppilot-gateway/src/main/resources/static/buyer
  git status --porcelain -- shoppilot-gateway/src/main/resources/static/workspace shoppilot-gateway/src/main/resources/static/buyer   # 必须为空（含未跟踪）
  ```
- **AC6 范围**：diff 只允许上述文件；不改后端、不改 SSE 契约、不改 README 契约行。

## Forbidden
- 改后端事件；改既有测试断言；把主动停止也判成失败；新增依赖；合并、关闭 PR。

---

## 实施记录

**环境**：独立 worktree `D:\orca\workspaces\ShopPilot\sp-sse-done`，分支 `shing26/sp-sse-done`，
base = `122bf91`（开工时 `git rev-parse HEAD` = `122bf91428b72c75d7b674b0fc891ccceb606e5e`，
`git status --short` 为空）。

**判定**：买家前端 P1 缺陷修复，不涉及后端事件、SSE 事件契约与 README 契约行；未新增依赖。

**改法**

1. `frontend-buyer/src/api.ts`：`streamAnswer` 内追踪 `sawDone`，仅在 `event: done` 帧到达时置真；
   流读完后把 `complete: sawDone` 随响应体返回。HTTP 200 不再等于「回答完整」。
2. `frontend-buyer/src/lib/chat.ts`：`settleAnswer` 在 200 分支最前面判 `body.complete === false`
   → `failed = true`；已有半句保留，空回答补既有文案「这次没有收到完整回答，可以重试，或直接转人工。」；
   note 说明「这次没有收到完整回答，可以重试；问题已经留在上面。」并返回 null（不刷新工单）。
   `complete` 为 `undefined`（旧调用点 / 旧存档）按完整回答处理，历史消息不追溯改判；
   499 与非 200 分支原样未动。
3. `frontend-buyer/src/components/ChatThread.vue`：无需改动。重试按钮既有条件
   `v-if="m.stopped || m.failed"` 已覆盖新的失败态（AC3），diff 为零。
4. `frontend-buyer/src/lib/chat.test.ts`：只追加 `describe('截断的流（无 done）')` 四条断言
   （截断且保留半句、截断且零 token、正常 done、499 主动停止），既有断言一条未改。

**旧实现必须红（已实测）**：把 `api.ts` 与 `lib/chat.ts` 临时回退到 `122bf91`、保留新测试后执行
`npx vitest run src/lib/chat.test.ts`，结果 `3 failed | 22 passed`：

- 「流读完但没有 done：判失败…」：`expected undefined to be true`（`target.failed` 未置位，被当成功）；
- 「一个 token 都没收到的截断流…」：同上；
- 「收到 done 的正常回答不判失败」：`complete` 为 `undefined`（新 API 形状不存在）；
- 499 用例在旧实现上通过，确认它是「不变」断言。

恢复实现后同一文件 25 条全绿。

**门禁（仓库根，2026-12-06）**

```
for app in frontend-workspace frontend-buyer; do (cd $app && npm ci --no-fund --no-audit \
  && npm run typecheck && npm run build && npm test); done
```

- `frontend-workspace`：typecheck 通过；build 成功；vitest 6 文件 / 30 测试全绿。
- `frontend-buyer`：typecheck 通过；build 成功；vitest 6 文件 / 58 测试全绿。
- `git diff --exit-code -- .../static/workspace .../static/buyer`：提交后为空。
- `git status --porcelain -- .../static/workspace .../static/buyer`：提交后为空（含未跟踪）。

**产物**：仅买家产物变化——
`static/buyer/assets/index-DNmPOXBs.js` 新增、`static/buyer/assets/index-BGZ-AuxX.js` 删除、
`static/buyer/index.html` 更新哈希；`static/workspace/**` 零变化。产物已入库。

**diff 清单（`git diff --name-only 122bf91...HEAD`，提交后核对）**

- `frontend-buyer/src/api.ts`
- `frontend-buyer/src/lib/chat.ts`
- `frontend-buyer/src/lib/chat.test.ts`
- `plans/design-s5-sse-done.md`
- `shoppilot-gateway/src/main/resources/static/buyer/index.html`
- `shoppilot-gateway/src/main/resources/static/buyer/assets/index-DNmPOXBs.js`（新增）
- `shoppilot-gateway/src/main/resources/static/buyer/assets/index-BGZ-AuxX.js`（删除）

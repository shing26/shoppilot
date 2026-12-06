# 契约 — ShopPilot 买家点踩反馈假成功（P1，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base main `9d0451482740994f13af390d93e36aafd2333cb8`（2026-12-06）。开工先 `git fetch origin main` 并确认以该 SHA 为基线。

审计事实（冻结前已核实，仍以你实测为准）：
- `frontend-buyer/src/App.vue:659-666` 只判断 `result.status` 2xx，随后标 `feedbackState='done'`、写 `target.feedback` 并清空草稿。
- `shoppilot-gateway/.../web/ChatController.java:193-195` 无论 `ack.feedbackId()` 是否为 null 都返回 200。
- `.../feedback/FeedbackService.java:133-136` biz-mock 不可达时返回 `new Ack(null, false, ...)`。
- 前端可据 `feedbackId == null` 判断未落库，不必改后端。

## Allowed paths
- `frontend-buyer/src/App.vue`
- `frontend-buyer/src/**/*.test.ts`（只允许新增/扩展本功能测试）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅构建产物）
- `plans/design-b3-sp-feedback.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 不假成功**：提交反馈后，仅当响应含非空 `feedbackId` 才进入 `done` 并清空草稿；`feedbackId` 为空时**不得**标成已评价，显示可见错误（如「反馈未送达，请重试」），保留草稿与当前选择，允许重试。
- **AC2 成功语义不变**：`feedbackId` 非空时行为与今天一致（done、清草稿）。
- **AC3 测试**：在 frontend-buyer 新增/扩展测试，至少两条：200+`feedbackId:null` → 错误态、非 done、草稿保留；200+非空 id → done。测试在旧实现上第一条必须红。
- **AC4 产物**：`frontend-buyer` 构建后 `shoppilot-gateway/src/main/resources/static/buyer/**` 随之更新并提交；`static/workspace` 不得变化。
- **AC5 门禁全绿**（`cd frontend-buyer`）：`npm ci`、`npm run test`、`npm run typecheck`、`npm run build`；随后 `git status --porcelain -- shoppilot-gateway/src/main/resources/static/buyer shoppilot-gateway/src/main/resources/static/workspace` 必须为空（产物已提交且二次构建无 diff）。
- **AC6 范围**：不改网关 Java、前端其它页面、接口；只允许上述文件。

## Forbidden
- 改后端让 null 也返回 200 以外语义；改现有测试断言；新增依赖；合并、关闭 PR。

## 交付
- 独立 worktree，分支从 base 起；提交并 push，开 PR 到 main（标题写清「买家反馈不再假成功」）。
- 你拥有这个 PR 直到可合并：盯 CI，失败就修，被要求改就改，然后回报。
- 回报：冻结 HEAD SHA、CI 状态、实测测试数与结果、旧实现红证据、diff 文件清单、产物二次构建 status。
- 不合并、不关闭 PR。

---

# 实施记录

## 身份与基线

- 仓库：`shing26/shoppilot`
- worktree：`D:\orca\workspaces\ShopPilot\b3-sp-feedback`
- 分支：`shing26/b3-sp-feedback`
- 基线（`git fetch origin main` 后核对）：`9d0451482740994f13af390d93e36aafd2333cb8` = `origin/main`
- 全部改动只在契约 Allowed paths 内。

## 实现

1. `frontend-buyer/src/App.vue`
   - 新增普通 `<script lang="ts">` 块，导出 `deliveredFeedbackId()` 与 `settleFeedback()`：
     - 只有 HTTP 2xx **且** `feedbackId` 为非空字符串才算落库（空串按未落库）。
     - 未落库：`feedbackState` 退回 `undefined`（不写 `done`）、不写 `feedback`；2xx 但 id 为空时错误文案固定为「反馈未送达，请重试」，非 2xx 仍用 `describe()` 的下游文案；返回原草稿对象。
     - 已落库：写 `feedback = draft.verdict`、`feedbackState = 'done'`、清错误；返回 `null`，由调用方清草稿与原因。
   - `submitFeedback()` 改为调用 `settleFeedback()`：返回非 null 时直接 `return`（草稿与原因原样保留，可改原因/重试）；返回 null 才清 `feedbackDraft` / `feedbackReason` 并 `persistChat()`。成功路径行为与旧实现一致。
   - 未改后端、接口、其它页面；未新增依赖。
2. `frontend-buyer/src/App.feedback.test.ts`（新增，3 条）
   - 200 + `feedbackId:null` → 非 done、无 feedback、错误「反馈未送达，请重试」、返回的草稿与传入同一对象（保留）。
   - 200 + `feedbackId:'fb-7f3c'` → done、feedback 写入、错误清空、返回 null（清草稿）。
   - 502 + 下游文案 → 非 done、保留草稿、展示下游文案。
3. 构建产物：`npm run build` 重新生成 `shoppilot-gateway/src/main/resources/static/buyer/**` 并提交；`static/workspace/**` 无改动。

## 旧实现红证据

1. **基线源码 + 新测试**（`git show 9d04514:frontend-buyer/src/App.vue` 临时替换后跑 `npx vitest run src/App.feedback.test.ts`）：
   - 结果：`Test Files 1 failed (1)` / `Tests 3 failed (3)`，失败原因 `TypeError: (0 , settleFeedback) is not a function`——基线没有该导出，测试无法通过。
2. **旧判定语义（仅看状态码）下的行为红**：把 `deliveredFeedbackId()` 临时改成「2xx 即算送达」后重跑同一文件：
   - 第一条 `HTTP 200 但 feedbackId 为空：回到错误态、不算已评价、草稿保留` 失败：
     `AssertionError: expected 'done' not to be 'done'`（旧逻辑把未落库标成 done）。
   - 第二条（非空 id）与第三条（非 2xx）通过，说明用例确实在区分「2xx」与「真的落库」。
   - 临时改动已还原（`grep TEMP-RED-EVIDENCE` 无命中）。

## 门禁实测（`cd frontend-buyer`）

| 命令 | 结果 |
| --- | --- |
| `npm ci` | 通过，88 packages |
| `npm run test` | 7 files / 61 tests 全绿（新增 3 条） |
| `npm run typecheck` | 通过（`vue-tsc --noEmit` 无输出） |
| `npm run build` | 通过，`index-Bj18F4FM.js` / `index-C4V0FbUT.css` |
| 提交后二次 `npm run build` + `git status --porcelain -- static/buyer static/workspace` | 空（产物已提交、二次构建无 diff） |

## CI

- PR：https://github.com/shing26/shoppilot/pull/13
- 首轮 `Build and JVM tests` 失败于 Maven Central `429 Too Many Requests`（下载 `maven-jar-plugin:3.5.0`，与本次改动无关）；`gh run rerun --failed` 后通过（2m32s）。
- `Handoff golden set`：通过（24s）。
- 合并态：`CLEAN` / `MERGEABLE`。

## 限制与说明

- 测试覆盖的是 `submitFeedback()` 实际调用的 `settleFeedback()` 状态转移，没有挂载整个 `App.vue`：本仓库没有 jsdom/happy-dom 或 `@vue/test-utils`，契约禁止新增依赖；页面上错误文案的渲染分支（`ChatThread.vue` 的 `m.feedbackError`）未改动，仍由现有 `v-if` 展示。
- 未改动 `ChatController` / `FeedbackService`：契约明确 null 仍返回 200，前端据 `feedbackId` 判定即可。


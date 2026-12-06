# 契约 — ShopPilot 刷新后展开订单卡不更新（P1，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base main `baf0279aaa06750356dc6c3539af221c58f90400`（2026-12-06）。

审计事实：
- `frontend-buyer/src/App.vue:380-402` `refreshOrders()` 只更新 `orders`；仅当订单从列表消失才清空展开态，从不重拉 `orderDetail` / `orderLogistics`。
- `:436-449` 详情与物流只在 `toggleOrder()` 首次展开时并行加载。
- `docs/trial/trial-script.md` T06 明确以「买家刷新订单卡」作为审批结果读回动作。

## Allowed paths
- `frontend-buyer/src/App.vue`
- `frontend-buyer/src/**/*.test.ts`（只新增/扩展本功能测试）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅构建产物）
- `plans/design-b4-sp-orders.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 刷新重拉详情**：存在 `expandedOrderNo` 时，`refreshOrders()` 在刷新列表后同时重拉该订单的详情与物流（并行），并用新数据更新展开卡（状态、退款进度、物流）。
- **AC2 竞态守卫**：刷新与用户切换/收起订单并发时，过期响应不得覆盖当前展开卡；复用 `toggleOrder` 已有的 orderNo/序号守卫模式。
- **AC3 无额外请求**：没有展开订单时刷新只拉列表；收起后不再拉详情。
- **AC4 测试**：新增/扩展测试：展开某单 → 刷新 → 断言详情与物流各被重拉且卡片显示新退款进度；切换订单后旧响应到达被丢弃。旧实现上第一条必须红。
- **AC5 门禁与产物**（`cd frontend-buyer`）：`npm ci`、`npm run test`、`npm run typecheck`、`npm run build`；`static/buyer/**` 重新构建提交、`static/workspace/**` 不变；二次构建后 `git status --porcelain -- static/buyer static/workspace` 为空。
- **AC6 范围**：不改接口/后端/其它页面；diff 只允许上述文件。

## Forbidden
- 改接口或服务端；改既有断言；新增依赖；合并、关闭 PR。

## 交付
独立 worktree，从 base 起分支；提交 push 并开 PR 到 main；自持 PR 到 CI 全绿；回报冻结 HEAD、CI、测试数与红证据、产物 status、diff 清单。不合并、不关闭。

---

# 实施记录

## 身份与基线

- 仓库：`shing26/shoppilot`
- worktree：`D:\orca\workspaces\ShopPilot\b4-sp-orders`
- 分支：`shing26/b4-sp-orders`
- 基线（`git fetch origin main` 后核对）：`baf0279aaa06750356dc6c3539af221c58f90400` = `origin/main`
- 全部改动只在契约 Allowed paths 内。

## 实现

1. `frontend-buyer/src/App.vue`
   - 普通 `<script lang="ts">` 块新增两个可测出口（沿用 `settleFeedback` 的下沉模式）：
     - `expandedOrderToReload(expandedOrderNo, orders)`：没展开（`''`）或该单已不在列表里返回 `''`，否则返回订单号——AC3 的「不额外请求」就落在这一句。
     - `loadExpandedOrder(token, orderNo, fetchDetail, fetchLogistics, stillCurrent, describeFailure)`：并行拉详情与物流，响应落地前再问一次 `stillCurrent`，过期返回 `null`；某一路非 200 时该路为 `null`，由调用方决定是否保留旧值。
   - `<script setup>` 新增 `orderLoadSeq` 读取序号：展开、收起、刷新都递增；`orderLoadGuard(seq, orderNo)` 同时核对序号与当前展开号。只比对订单号不够——A→刷新→B→再切回 A 时，A 的旧响应会命中同号。
   - `toggleOrder()` 改用 `loadExpandedOrder()`，语义不变（切换即清卡、加载态、失败展示），新增 `orderLoadSeq` 守卫。
   - `refreshOrders()` 在列表落地后用 `expandedOrderToReload()` 判定：无展开卡/已消失→清卡并作废在途读取；仍展开→递增序号并重拉详情与物流，成功后写回状态、退款进度与物流。刷新是静默的：某一路失败保留卡上旧内容，不把卡片清空（详情一路若本来就没有内容，才展示错误文案）。
   - 未改接口、后端、其它页面；未新增依赖。
2. `frontend-buyer/src/App.orders.test.ts`（新增，4 条）
   - 展开某单后刷新：`expandedOrderToReload()` 返回该单；详情与物流各被调用一次，结果带回 `refundReview: 'RELEASED'` 与新物流节点。
   - 切换订单后旧响应到达：序号与展开号都变，`loadExpandedOrder()` 返回 `null`，调用方不得写回。
   - 没有展开订单 / 该单已不在列表：`expandedOrderToReload()` 返回 `''`，因此不拉详情。
   - 物流 502 时详情仍可用、物流一路为 `null`（保留旧值），详情错误为空。
3. 构建产物：`npm run build` 重新生成 `shoppilot-gateway/src/main/resources/static/buyer/**` 并提交；`static/workspace/**` 无改动。

## 旧实现红证据

- 把 `frontend-buyer/src/App.vue` 临时替换为基线版本（`git show baf0279:frontend-buyer/src/App.vue`）后跑 `npx vitest run src/App.orders.test.ts`：
  - `Test Files 1 failed (1)` / `Tests 4 failed (4)`。
  - 第一条失败原因：`TypeError: (0 , expandedOrderToReload) is not a function`——基线没有该出口，刷新路径也无从重拉。
  - 临时替换已还原（`git diff --stat -- frontend-buyer/src/App.vue` 恢复为本次改动）。

## 门禁实测（`cd frontend-buyer`）

| 命令 | 结果 |
| --- | --- |
| `npm ci` | 通过 |
| `npm run test` | 8 files / 65 tests 全绿（新增 4 条） |
| `npm run typecheck` | 通过（`vue-tsc --noEmit` 无输出） |
| `npm run build` | 通过，`index-usxij0SU.js` / `index-3MUfd-4t.css` |
| 提交后二次 `npm run build` + `git status --porcelain -- static/buyer static/workspace` | 空 |

## CI

- PR：https://github.com/shing26/shoppilot/pull/14
- 实现 HEAD（代码 + 测试 + 产物）：`add53717427c3bb36e147071476e8902dd766d84`
- `Build and JVM tests`：通过（2m23s，含前端构建与 vitest）。
- `Handoff golden set`：通过（20s）。
- 合并态：`CLEAN` / `MERGEABLE`。

## 限制与说明

- 本仓库没有 jsdom / `@vue/test-utils`，契约禁止新增依赖；测试不挂载整个 `App.vue`，但已不再只测 helper：状态机下沉为 `createOrdersPanel()`，`<script setup>` 与测试实例化同一份 `refreshOrders()` / `toggleOrder()`，断言的是入口接线（详见下节整改）。「卡片渲染」断言落在直接喂给 `SideActivity` 的 `orderDetail` / `orderLogistics` 状态上。
- 刷新失败时的策略是「保留卡上已有内容」而不是清空：刷新动作的目标是读回新结果，短暂的下游失败不应让买家丢掉已经看到的详情与物流。

---

# Verifier 复核整改（2026-12-06）

独立 Verifier 在冻结 HEAD `2109179` 判定 **AC4 FAIL**：把 `refreshOrders()` 临时改回「只刷列表」、保留两个 helper 导出后，`App.orders.test.ts` 仍 4/4 绿——测试只验证 `expandedOrderToReload()` / `loadExpandedOrder()`，从未接线 `refreshOrders()` / `toggleOrder()`；实现方自报的红是缺失导出导致的导入级红，不算行为级。

Allowed paths 不变，整改：

1. `frontend-buyer/src/App.vue`
   - 新增可测工厂 `createOrdersPanel(deps)`（普通 `<script>` 块）：承载列表/展开卡的响应式状态、读取序号与守卫，并定义 `refreshOrders()`、`toggleOrder()`、`resetOrders()`。`<script setup>` 只注入真实下游（`myOrders` / `orderDetail` / `orderLogistics` / `describe`），模板与各调用点保持不变；`signOut()` 改调 `resetOrders()`。
   - 因此测试与产品走的是**同一个入口函数**，不是旁路 helper。
2. `frontend-buyer/src/App.orders.test.ts` 重写为 6 条行为测试：
   - 展开某单（`toggleOrder`）→ 刷新（`refreshOrders`）→ 详情与物流各被请求两次，卡片状态拿到新 `refundReview` 与新物流节点；
   - 切换订单后旧响应到达被丢弃（新卡保持 SP-2）；
   - 收起后旧响应到达被丢弃（卡片保持空）；
   - 刷新在途时切单：刷新响应到达被丢弃，不覆盖新卡；
   - 从未展开 / 收起后刷新只拉列表，不发详情与物流请求；
   - 刷新时物流失败：详情照常更新、物流保留旧值。
3. 构建产物重新生成并提交。

## 行为级红证据

临时把 `refreshOrders()` 在 `orders.value = result.body` 后插入 `return`（即旧语义「只刷列表」），运行 `npx vitest run src/App.orders.test.ts`：

```text
× 展开某单后点刷新：详情与物流各重拉一次，卡片读到新的退款进度
  → expected "spy" to be called 2 times, but got 1 times   (fetchDetail)
× 刷新在途时切到别的单：刷新响应到达被丢弃，不覆盖新卡
  → expected false to be true                              (until: 刷新未发详情请求)
Tests  2 failed | 4 passed (6)
```

失败点是行为级：刷新没有发出详情/物流请求，而不是缺失导出。还原后 6/6 绿。

## 门禁实测（`cd frontend-buyer`）

| 命令 | 结果 |
| --- | --- |
| `npm run test` | 8 files / 67 tests 全绿（本文件 6 条） |
| `npm run typecheck` | 通过（无输出） |
| `npm run build` | 通过，`index-0_Dhaaom.css` / `index-BS5nwFCu.js` |
| 提交后二次 `npm run build` + `git status --porcelain -- static/buyer static/workspace` | 空 |
| `static/workspace/**` | 无改动 |

实现 HEAD（代码 + 测试 + 产物）：`06c86a84bba469e34e7e5800628e424db30c0e68`。

## CI（整改后）

- PR：https://github.com/shing26/shoppilot/pull/14
- run：https://github.com/shing26/shoppilot/actions/runs/47645298614
- `Build and JVM tests`：pass（2m23s，含前端 vitest）
- `Handoff golden set`：pass（23s）
- 合并态：`CLEAN` / `MERGEABLE`（不合并、不关闭，等原 Verifier 复核签收）。

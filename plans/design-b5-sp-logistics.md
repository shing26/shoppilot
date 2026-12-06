# 契约 — ShopPilot 物流失败被伪装成「还没有轨迹」（P2，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base master `6c7001a1db072f2e0d4ebc8dc2d0a0f6b8489ff8`（第四批合并后）。

审计事实（行号可能随 base 漂移，按符号定位）：
- `frontend-buyer/src/App.vue` 的物流加载只有 `if (logistics.status === 200)` 分支，无失败分支；`orderLogistics` 保持 null。
- `frontend-buyer/src/components/OrderCard.vue` 空态文案「还没有物流轨迹。订单发货后会在这里逐个出现节点。」，失败与「确实无轨迹」共用。
- 详情失败已有 `orderDetailError` 对应状态，物流失败没有对应状态。

## Allowed paths
- `frontend-buyer/src/App.vue`
- `frontend-buyer/src/components/OrderCard.vue`
- `frontend-buyer/src/App.logistics.test.ts`（新增）
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅构建产物）
- `plans/design-b5-sp-logistics.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 失败不再伪装空态**：物流请求非 2xx、网络异常、回执解析失败时，展开卡片物流区显示明确的「物流查询失败」错误态（可带简短原因）；只有 200 且节点为空时才显示原「还没有物流轨迹」空态。
- **AC2 可重试**：错误态提供「重试」，只重拉当前展开订单的物流（不整页刷新、不重拉列表/详情）；请求在途时按钮禁用，成功后切回轨迹/空态，失败保持错误态。
- **AC3 竞态**：切换展开订单、收起、重复重试时，过期物流响应不得覆盖当前卡片（复用现有 orderLoadSeq/订单身份校验或等价机制）。
- **AC4 不回归**：订单列表刷新（第四批）、详情失败态、订单展开/收起行为不变；workspace 相关行为不变。
- **AC5 测试**：新增 `App.logistics.test.ts`，从用户入口驱动（展开订单 → 注入物流失败 → 断言错误态 → 点重试 → 断言重新请求并渲染）；至少一条必须行为级红：把失败分支临时改回 base（保留导出）后测试因「错误态缺失/重试未请求」而失败，而不是编译/缺导出错误。
- **AC6 门禁全绿**（仓库根）：
  ```
  cd frontend-buyer && npm ci && npm run test && npm run typecheck && npm run build
  ```
  构建产物提交到 `static/buyer/**`；`static/workspace/**` 不得改动；二次构建后 `git status --porcelain -- shoppilot-gateway/src/main/resources/static/buyer shoppilot-gateway/src/main/resources/static/workspace` 为空。
- **AC7 范围**：diff 只允许上述文件；无新依赖；不改接口/网关。

## Forbidden
- 只改文案不改状态；把失败仍渲染成空态；改既有断言换绿；跳测；新增依赖；合并、关闭 PR。

## 交付
独立 worktree，从 base 起分支；提交 push 并开 PR 到 master；自持 PR 到 CI 全绿；回报冻结 HEAD、CI、实测测试数、旧实现红原始输出、diff 清单、产物核对。不合并、不关闭。

---

# 实施记录

## 身份与基线

- 仓库：`shing26/shoppilot`
- worktree：`D:\orca\workspaces\ShopPilot\b5-sp-logistics`
- 分支：`shing26/b5-sp-logistics`
- 基线：`6c7001a1db072f2e0d4ebc8dc2d0a0f6b8489ff8` = `origin/main`（仓库默认分支是 `main`，PR 目标随之，契约里的 master 按实际默认分支处理）
- 全部改动只在契约 Allowed paths 内。

## 实现

1. `frontend-buyer/src/App.vue`
   - 新增 `isLogisticsReceipt(body)`：按形状判定回执（`nodes` 数组）。`frontend-shared` 的
     `request()` 在响应体不是 JSON 时仍返回原 HTTP 状态（可能是 200）加 `{message}`，只看
     `status === 200` 会把「回执解析失败」读成「确实没有轨迹」——AC1 的第三种失败就落在这里。
   - 新增 `readLogistics(result, describeFailure)`：折成「有轨迹 / 确实为空 / 失败」三种结局；
     非 2xx、网络异常（status 0）与回执形状不对统一给出以「物流查询失败」开头的文案。
   - `loadExpandedOrder()` 增加 `readLogisticsReceipt` 入参，`ExpandedOrderData` 增加
     `logisticsError`；详情一路的 `error` 语义不变。
   - `createOrdersPanel()` 新增 `orderLogisticsError` / `orderLogisticsLoading` 两个状态与
     `retryLogistics()` 入口：只重拉当前展开订单的物流，不重拉列表/详情；在途时直接返回
     （按钮禁用）。**在途期间不清错误文案**——卡片以「有错误」为条件画失败态，先清掉会
     把错误文案与重试按钮一起摘掉，`disabled` 与「重试中…」永远不会显示；只有成功回执
     才把错误清空，失败则覆盖回新的失败文案。
   - 竞态复用既有 `orderLoadSeq` + `orderLoadGuard(seq, orderNo)`：重试、切换订单、收起、
     刷新都会递增序号，过期响应在写回前被丢弃；收起/切换同时复位重试在途态。
   - 刷新保持第四批的静默语义：已有轨迹时失败不覆盖、不弹错误；卡上本来没有轨迹才亮错误。
   - `<script setup>` 用 `provide` 把这份状态与重试入口下发给展开卡。
2. `frontend-buyer/src/components/OrderCard.vue`
   - 物流区新增失败分支：`role="alert"` 的错误文案 + 「重试」按钮（`:disabled` 绑定在途态，
     在途文案「重试中…」）；空态只在 `logistics` 非 null 且节点为空时显示。
   - 状态与重试入口通过 `inject` 取得。本轮契约 Allowed paths 不含 `SideActivity.vue`，
     中间层不能加 props/emits；provide/inject 让卡片跨过中间层拿到同一份状态，避免在
     中间层转发或在卡片里复制数据。
3. `frontend-buyer/src/App.logistics.test.ts`（新增，11 条）
   - 从 `toggleOrder()` / `retryLogistics()` / `refreshOrders()` 入口驱动：502、网络异常、
     200 但回执不可解析都进入错误态；200 + 空节点才是空态。
   - 重试只重拉物流（`fetchDetail` / `fetchOrders` 不增加），成功切回轨迹、失败保持错误态；
     在途时重复点击不再发请求。
   - 重试在途时切换订单 / 收起，过期响应不覆盖当前卡片；刷新恢复后清错误；登出清空。
   - 多数渲染断言落在喂给卡片的 `orderLogistics` / `orderLogisticsError` 响应式状态上
     （与第四批同一口径）。「在途时错误文案还在、按钮 disabled 且写着重试中…」那一条用
     `vue/server-renderer` 把真实 `OrderCard` 渲成 HTML 再断言——它随 `vue` 一起发布，
     不是新增依赖，也不需要 jsdom。
4. 构建产物：`npm run build` 重新生成 `shoppilot-gateway/src/main/resources/static/buyer/**`
   并提交；`static/workspace/**` 无改动。

## 旧实现红证据

做法：把 `readLogistics()` 临时改回 base 的「`status !== 200` 只返回 null、没有错误文案」
分支（`isLogisticsReceipt` / `LogisticsRead` / `retryLogistics` 等导出全部保留），再跑
`npm run test`。红来自行为断言，不是编译或缺少导出：

```
FAIL  src/App.logistics.test.ts > 物流失败不再伪装空态 > 物流接口 502：展开卡进入错误态，详情照常渲染
AssertionError: expected '' to contain '物流查询失败'
...
FAIL  src/App.logistics.test.ts > 物流失败不再伪装空态 > 点重试：只重拉当前展开订单的物流，成功后切回轨迹
AssertionError: expected '' to contain '物流查询失败'
...
Test Files  1 failed | 8 passed (9)
     Tests  7 failed | 70 passed (77)
```

7 条红全部是 `AssertionError`（错误态缺失）；同一命令行里没有 TS/Vite 编译错误，
丢回真实实现后 77/77 全绿。原始输出保存在本机
`...\orca\chat-scratch\60039bf748d6cc499ca65dbf2a69bccc\b5-red.log`，不入库。

## 复核整改（AC2「在途禁用」）

Verifier 结论为 FAIL，唯一阻断项：`retryLogistics()` 在发请求前先清
`orderLogisticsError`，而卡片以「error 非空」为条件画失败态，于是点重试的瞬间错误文案
与按钮一起消失，`disabled` / 「重试中…」成了死代码。

整改：删掉请求前的清空；错误只在成功回执后由 `readLogistics()` 的空串清除。新增入口级
测试「重试在途：错误文案、禁用按钮与「重试中…」仍真实渲染，成功后切回轨迹」，把真实
`OrderCard` 用 `vue/server-renderer` 渲成 HTML 断言：

```
FAIL  src/App.logistics.test.ts > 物流失败不再伪装空态 > 重试在途：错误文案、禁用按钮与「重试中…」仍真实渲染，成功后切回轨迹
AssertionError: expected '' to contain '物流查询失败'
     Tests  1 failed | 0 passed (1)
```

红来自把临时补丁（`orderLogisticsError.value = ''` 加回请求前）跑出来的行为断言；补丁
移除后 78/78 全绿。原始输出保存在本机
`...\orca\chat-scratch\60039bf748d6cc499ca65dbf2a69bccc\b5-ac2-red.log`，不入库。

## 门禁实测（`cd frontend-buyer`）

| 命令 | 结果 |
| --- | --- |
| `npm ci` | 通过 |
| `npm run test` | 9 files / 78 tests 全绿（新增 1 file / 11 条） |
| `npm run typecheck` | 通过（`vue-tsc --noEmit` 无输出） |
| `npm run build` | 通过 |
| 二次 `npm run build` + `git status --porcelain -- static/buyer static/workspace` | 空（构建产物可复现；workspace 未动） |

以上在 `npm ci` 重装依赖后重跑一遍，结果相同；第二次构建后两个静态目录的 `git status`
仍为空。

## 本机全量校验（补充）

- `./mvnw.cmd -B -ntp verify` 首次与 `npm ci` 并发执行时，`shoppilot-biz-mock` 出现
  96 个 `ClassNotFoundException: org.hibernate.internal.util.collections.CaseInsensitiveDictionary`
  （同一时段 git 也报过 `inflate: out of memory`，属本机内存压力）；该模块源码与本次 diff 无关。
- 串行重跑 `./mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test`：116 tests / 0 failure 通过。
- CI 的完整 `mvnw verify`（干净 runner）通过，以此为准。

## CI

- PR：https://github.com/shing26/shoppilot/pull/15（目标 `main`；仓库默认分支是 `main`，无 `master`）
- 工作流 `ci-subset`：`Handoff golden set`、`Build and JVM tests`（含两个前端的
  `npm ci` / `typecheck` / `build` / 产物逐字节断言 / `vitest`）。
- 本分支只改买家端源码与 `static/buyer/**`，CI 对 `static/workspace/**` 的产物断言不受影响。

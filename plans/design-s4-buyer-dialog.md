# 契约 — ShopPilot 买家端改密弹窗并入统一弹层（S4，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base = origin/main `ff03d23`（2026-12-06 核实）。
事实（冻结前已在 base 上逐条核实）：
- `frontend-buyer/src/components/PasswordDialog.vue`：scoped `.mask`（`z-index:60`、`rgba(18,24,22,.42)`）、scoped `.dialog`、scoped `.actions`；**无 Esc、无焦点陷阱**；scoped `.err` 用 `var(--danger-ink)`——该变量未定义，而 `styles/base.css:39-41` 已有 `.err{color:var(--rose)}`，scoped 规则覆盖后错误文字实际不是错误色。
- `frontend-buyer/src/styles/base.css`：有 `.err`，**没有** `.scrim` / `.dialog` / `.dialog-actions`。
- `frontend-buyer` 已依赖 `frontend-shared`（`file:../frontend-shared`），其 `src/dialog.ts:30` 的 `trapDialogFocus(container, onClose)` 可直接用（工作台 S3 已接入同一函数）。
- 层叠现状：App.vue 反馈层 40 / 35，SessionDrawer、TicketDrawer 50，改密弹窗 60。
- 构建：`frontend-buyer/vite.config.ts` 的 outDir 是 `shoppilot-gateway/src/main/resources/static/buyer`，产物入库；CI「Build and JVM tests」里的 frontend builds 步骤会重跑 workspace + buyer 构建并核对产物（S3 已验证）。
- 买家端有 vitest（`npm run test`），尚无组件测试。

## Allowed paths
- `frontend-buyer/src/components/PasswordDialog.vue`
- `frontend-buyer/src/components/PasswordDialog.test.ts`（新增）
- `frontend-buyer/src/styles/base.css`
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅 `npm run build` 重建产物）
- `plans/design-s4-buyer-dialog.md`（契约原样 + 实施记录）

## Acceptance criteria
- **AC1 共享弹层**：PasswordDialog 根容器改用 `class="scrim"`、内容区 `class="dialog"` + `tabindex="-1"`、按钮容器 `class="dialog-actions"`；在买家端 `base.css` 新增 `.scrim` / `.dialog` / `.dialog-actions`（视觉与工作台同族：同遮罩色系、同圆角/阴影语言；`.scrim` 的 z-index 定为 60，保持在 Session/Ticket 抽屉 50 与反馈层 40 之上）。删除该组件 scoped 的 `.mask` / `.dialog` / `.actions`。
- **AC2 键盘礼让**：接入 `trapDialogFocus`：Esc 关闭、Tab 圈在弹窗内、打开时焦点落在第一个口令输入框、关闭后焦点回还打开它的控件；保存中（`busy`）Esc/取消/遮罩点击都不关闭。
- **AC3 错误色修正**：删除 scoped `.err` 与 `--danger-ink`，错误统一走 base.css 的 `.err`（`--rose`），保留 `role="alert"`。字段、`autocomplete`、校验逻辑、`name="password"` 等既有属性不变。
- **AC4 测试**：新增 `PasswordDialog.test.ts`（vitest，参考工作台 S3 的 SSR + 源码断言方式）：根容器含 `scrim`、内容区含 `dialog` 与 `tabindex="-1"`、源码使用 `trapDialogFocus`、busy 守卫存在、错误色引用 `--rose`；断言在旧实现下会红（PR 写论证）。
- **AC5 构建产物**：`cd frontend-buyer && npm run build` 后 `static/buyer/**` 的变化全部提交；再次构建无 diff、无未跟踪；`static/workspace/**` 无变化。
- **AC6 CI**：PR head 的「Build and JVM tests」（含 Frontend builds workspace + buyer）与「Handoff golden set」通过。

## Verification commands（实现方亲自跑，Verifier 重跑）
```
cd frontend-buyer
npm ci
npm run test
npm run typecheck
npm run build
```
构建后（提交前应只有 static/buyer 变化；提交后应为空）：
```
git status --porcelain -- shoppilot-gateway/src/main/resources/static/buyer shoppilot-gateway/src/main/resources/static/workspace
git status --porcelain
```

## Forbidden
- 改 `frontend-workspace/**`、`frontend-shared/**`、网关/AuthFilter、登录/改密协议。
- 改买家端其它组件或 App.vue 行为；改 CI。
- 手改 `static/buyer/**` 产物（只能是构建输出）；提交 `static/workspace/**` 变化。
- 合并、关闭 PR。

## 工作要求（S4 / Cc item 93）
1. 在 D:/ShopPilot 的独立 worktree/分支工作（建议 feat/design-s4-buyer-dialog），不要动主工作树。
2. 第一个 commit 把上面契约原样写入 plans/design-s4-buyer-dialog.md。
3. 只改 Allowed paths 内的文件；超出即停并回报。
4. 亲自跑完全部 Verification commands；构建产物必须随源码提交（static/buyer），二次构建无 diff、static/workspace 不变。
5. 开 PR 指向 main；PR 描述含契约摘要、改动面、验证结果、AC4 的“旧实现会红”论证、风险。
6. 你拥有这个 PR 直到可以合并：盯 CI（Build and JVM tests 含 Frontend builds workspace + buyer、Handoff golden set）与 review，失败或被打回自行修，修好再回报。不要合并、不要自行关闭。
7. 完成后回报：分支、HEAD SHA、PR 完整 URL、CI 状态。
8. 不引入新依赖、不改设计语言、不做契约外的顺手重构。

---

## 实施记录

- 分支 `feat/design-s4-buyer-dialog`，base `origin/main` `ff03d23`；PR #11。
- `PasswordDialog.vue`：根容器改为 `scrim`（保留 `role="presentation"`，`@click.self` 走 `requestClose`）；内容区改为 `dialog` + `tabindex="-1"`，保留 `role="dialog"` / `aria-modal` / `aria-labelledby`；按钮容器改为 `dialog-actions`，取消按钮 `:disabled="busy"`；删除 scoped `.mask` / `.dialog` / `.dialog h2` / `.actions` / `.err`；接入 `trapDialogFocus(panel, requestClose)`，`onUnmounted` 释放并把焦点还给打开它的控件；`requestClose` 在 `busy` 时直接返回。
- `base.css`：新增 `.scrim`（z-index 60、`rgba(20, 22, 26, .38)`）、`.dialog`（`--radius-lg` / `--shadow-3`、宽度维持 420px）、`.dialog h2`、`.dialog-actions`；错误文字走既有 `.err`（`--rose`）。
- `PasswordDialog.test.ts`：新增 4 条（共享外壳与 `tabindex`；页级 `.scrim` 的 z-index 60；`.err` 的 `--rose` 且无 `--danger-ink`；`trapDialogFocus` 与 busy 守卫）。
- 验证：`npm ci` / `npm run test`（6 files / 54 tests，含 PasswordDialog 4）/ `npm run typecheck` / `npm run build` 全通过；提交产物后完整重跑一次，二次构建无 diff、无未跟踪文件，`static/workspace/**` 无变化，`git status --porcelain` 为空。
- AC4 旧实现会红：把组件临时换回 `ff03d23` 版本、保留新测试与 `base.css`，同一测试文件结果 `3 failed | 1 passed`（只有只读 `base.css` 的断言通过）；恢复 HEAD 后工作树干净。
- 已知差异：`.dialog` 宽度取买家弹窗原有 420px（工作台为 540px），其余遮罩色、圆角、阴影与工作台同族；标题字号随共享 `.dialog h2` 由 19px 变为 17px。


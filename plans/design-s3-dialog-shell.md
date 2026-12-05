# 契约 — ShopPilot 改密弹窗并入统一弹层（S3，冻结 v1.0）

## 基线
仓库 shing26/shoppilot，base = origin/main `61da7c6`（S2 已合入，2026-12-05 核实）。
事实（冻结前已在 base 上核实）：
- `frontend-workspace/src/components/PasswordDialog.vue` 自带 scoped `.mask`（`:71-77`，z-index 80、rgba(10,14,20,.55)）与 scoped `.dialog`、`.actions` 重复定义；无 Esc、无焦点陷阱、无焦点回还。
- `RefundDialog.vue` / `ResolveDialog.vue` 已用共享 `.scrim`（`styles/base.css:134-143`，z-index 30）+ 共享 `.dialog`（`:145-157`）+ `frontend-shared` 的 `trapDialogFocus`（Esc / Tab 圈定 / 焦点进入与回还，round46 票 193）。
- `trapDialogFocus(container, onClose)` 在 `frontend-shared/src/dialog.ts:30`，浅色无关、无框架依赖；容器需 `tabindex="-1"`。
- `PasswordDialog.test.ts` 现有 2 条（含 `.err` 必须用 `--rose`）。
- CI「Frontend builds (workspace + buyer, 0-token)」要求 `static/workspace/**` 重建产物随源码提交，二次构建无 diff；`static/buyer/**` 不得变化。

## Allowed paths
- `frontend-workspace/src/components/PasswordDialog.vue`
- `frontend-workspace/src/components/PasswordDialog.test.ts`（只追加测试，不改既有断言）
- `plans/design-s3-dialog-shell.md`（契约原样 + 实施记录）
- `shoppilot-gateway/src/main/resources/static/workspace/**`（仅 `npm run build` 重建产物）

## Acceptance criteria
- **AC1 共享弹层**：PasswordDialog 根容器改用 `class="scrim"`，内容区改用 `class="dialog"` + `tabindex="-1"`；删除 scoped `.mask`、scoped `.dialog`、scoped `.actions`；按钮容器改用共享 `.dialog-actions`。保留 `role="dialog"`、`aria-modal="true"`、`aria-labelledby`。
- **AC2 键盘礼让**：接入 `trapDialogFocus(panel, onClose)`：Esc 关闭、Tab 圈在弹窗内、打开时焦点落在第一个口令输入框、关闭后焦点还给打开它的控件。
- **AC3 busy 守卫**：保存进行中（`busy`）时 Esc、取消按钮、遮罩点击都不得关闭（`trapDialogFocus` 的 onClose 回调里守卫），避免请求在途时界面消失。
- **AC4 结构不回归**：字段与校验不变（`name`/`autocomplete` 语义、新口令 ≥8、两次一致）；`.err` 仍用 `--rose` 且 `role="alert"`；成功/失败行为不变。既有 2 条测试原样通过。
- **AC5 视觉一致**：改密弹窗与退款/结单弹窗同一遮罩颜色、同一层叠（不再有 z-index 80 的私有遮罩）；全仓只剩一套遮罩定义（`.scrim`）。
- **AC6 测试**：`PasswordDialog.test.ts` 追加：根容器含 `scrim`、内容区含 `dialog` 与 `tabindex="-1"`、源码使用 `trapDialogFocus`、busy 守卫存在；旧实现下会红（PR 写论证）。
- **AC7 构建产物**：`npm run build` 后 `static/workspace/**` 的变化全部提交；再次构建无 diff、无未跟踪文件；`static/buyer/**` 无变化。
- **AC8 CI**：PR head 的「Frontend builds (workspace + buyer, 0-token)」与「Handoff golden set」通过。

## Verification commands（实现方亲自跑，Verifier 重跑）
```
cd frontend-workspace
npm ci
npm run test
npm run typecheck
npm run build
```
构建后：
```
git status --porcelain -- shoppilot-gateway/src/main/resources/static/workspace shoppilot-gateway/src/main/resources/static/buyer   # 必须为空
git status --porcelain                                                                                                              # 不得有未提交文件
```

## Forbidden
- 改登录/改密协议、后端、其它两个弹窗的行为；改 FeedBackLayer/全局 z-index 体系；改 CI。
- 手改 `static/workspace/**` 产物（只能是构建输出）；提交 `static/buyer/**` 变化。
- 改或弱化既有测试；删测试；合并、关闭 PR。

## 工作要求（S3 / Cc item 91）
1. 在 D:/ShopPilot 的独立 worktree/分支工作（建议 feat/design-s3-dialog-shell），不要动主工作树。
2. 第一个 commit 把上面契约原样写入 plans/design-s3-dialog-shell.md。
3. 只改 Allowed paths 内的文件；超出即停并回报。
4. 亲自跑完全部 Verification commands，贴命令与结果到 PR 描述；构建产物必须随源码提交，二次构建无 diff。
5. 开 PR 指向 main；PR 描述含契约摘要、改动面、验证结果、AC6 的“旧实现会红”论证、风险。
6. 你拥有这个 PR 直到可以合并：盯 CI 与 review（特别是「Frontend builds (workspace + buyer, 0-token)」与「Handoff golden set」），失败或被打回自行修，修好再回报。不要合并、不要自行关闭。
7. 完成后回报：分支、HEAD SHA、PR 完整 URL、CI 状态。
8. 不引入新依赖、不改设计语言、不做契约外的顺手重构。

---

## 实施记录

- 分支 `feat/design-s3-dialog-shell`，base `origin/main` `61da7c6`；PR #10。
- `PasswordDialog.vue`：根容器改为 `scrim` 并保留 `role="presentation"`；内容区改为 `dialog` + `tabindex="-1"`，保留 `role="dialog"` / `aria-modal` / `aria-labelledby`；按钮容器改为 `dialog-actions`；删除 scoped `.mask` / `.dialog` / `.actions` 与 z-index 80 私有遮罩；scoped 只留字段、输入与 `.err` 排版。接入 `trapDialogFocus(panel, requestClose)`，`requestClose` 在 `busy` 时直接返回，取消按钮同时 `:disabled="busy"`。
- `PasswordDialog.test.ts`：只追加 2 条（共享 scrim/dialog 外壳与 `tabindex`；`trapDialogFocus` 与 busy 守卫），既有 2 条未改。
- 验证：`npm ci` / `npm run test`（6 files / 30 tests，含 PasswordDialog 4）/ `npm run typecheck` / `npm run build` 全通过；提交产物后完整重跑一次，二次构建无 diff、无未跟踪文件，`static/buyer/**` 无变化。
- AC6 旧实现会红：把组件临时换回 `a16fd8f` 版本后跑同一测试文件，结果 `2 failed | 2 passed`；恢复 HEAD 后工作树干净。
- AC5 范围（协调方裁决）：工作台侧（`frontend-workspace` + `styles/base.css`）已统一为 `.scrim`；买家端 `frontend-buyer/src/components/PasswordDialog.vue` 仍保留自建 scoped `.mask`（z-index 60），属已知差异，本轮不动，留作后续单独一批处理（需放开 buyer 产物并单独验证）。


# S2 ShopPilot 登录 / 改密表单可用性

## 背景
LoginCard.vue 的口令字段没有 autocomplete、三个输入都没有 name（密码管理器识别不了）；提交按钮始终可点，App.vue 的 doLogin 没有 busy 状态，慢网连点会重复发登录请求；错误只是普通 `<p class="err">`。PasswordDialog.vue 的 .err 使用 var(--danger-ink)，而该变量未定义，错误文字实际是普通正文色。

## Allowed paths（D:/ShopPilot）
- frontend-workspace/src/components/LoginCard.vue
- frontend-workspace/src/components/PasswordDialog.vue
- frontend-workspace/src/App.vue（仅登录 busy 相关）
- frontend-workspace/src/components/*.test.ts（新增/增补登录表单测试）
- frontend-workspace/src/styles/**（仅当需要定义/修正 --danger-ink 或 .err 颜色）
- plans/design-s2-login-form.md（新增，本契约冻结版）

## Acceptance criteria
AC1 登录与改密表单：口令字段带正确 autocomplete（账号用 username，口令用 current-password），输入有 name；店铺编号是自有字段，不得硬套 organization 等浏览器语义导致自动填错。
AC2 登录提交有 busy：请求进行中按钮禁用并显示「登录中…」；双击提交只产生一次 /auth/login 请求；演示登录与账号登录的 busy 互不串。
AC3 错误以错误色呈现：修掉未定义的 --danger-ink（或改用 --rose/既定错误令牌），错误块对读屏可感知（role="alert" 或等效）。
AC4 不改登录/改密协议与后端行为，不新增必填校验改变现有提交条件。
AC5 npm run test / typecheck / build 全绿；新增断言覆盖 autocomplete/name、busy 防重、错误色。

## Verification commands
- cd frontend-workspace && npm run test
- cd frontend-workspace && npm run typecheck
- cd frontend-workspace && npm run build

## Forbidden
- 改后端、改认证协议、加依赖、动 frontend-shared、顺手重构其它视图；改设计语言（配色体系）。

## 工作要求
1. 在 D:/ShopPilot 的独立 worktree/分支工作（建议 feat/design-s2-login-form），不要动主工作树（D:/ShopPilot 有既存未提交改动，不属于你）。
2. 第一个 commit 把上面契约原样写入 plans/design-s2-login-form.md。
3. 只改 Allowed paths 内的文件；超出即停并回报，不要自行放宽。注意 S1 刚合入 FeedbackLayer，App.vue 的登录 busy 不要与反馈层打架。
4. 亲自跑完全部 Verification commands，贴命令与结果到 PR 描述。
5. 先 grep 确认 --danger-ink 在 frontend-workspace 与 frontend-shared 里是否真有定义；若无，在 Allowed 范围内修正或改用既有错误色令牌，不要新造一套色。
6. 开 PR 指向 main；PR 描述含契约摘要、改动面、验证结果、风险。
7. 你拥有这个 PR 直到可以合并：盯 CI 与 review，失败或被打回自行修，修好再回报。不要合并、不要自行关闭。
8. 完成后回报：分支、HEAD SHA、PR 完整 URL、CI 状态、git status --short、未覆盖点。
9. 不引入新依赖、不改设计语言、不做契约外的顺手重构。

## 环境备注
- Windows + PowerShell；bash/WSL 不可用，rg 不可用（用 Select-String / git grep）。
- 前端命令在 frontend-workspace 目录执行。
- 不删改弱化既有断言；契约前提不成立（例如该字段其实已有 autocomplete、或 --danger-ink 已在别处定义）就停下报 blocker，不要用近似值凑 AC。

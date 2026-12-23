# 262 Aftercare 视觉对齐 · 冻结实现契约

基线：`origin/main` @ `931bd8f720b47f4a4632a442eacdf06e23a46b2e`（PR #38 已并入）。
分支：`shing26/acva-visual-align-262`。工作树开工前仅有 Maven wrapper 的 CRLF/LF 既有改动，未纳入本批。
唯一版式事实源：`plans/262-aftercare-visual-align-contract.md`（Muse 包原样拷贝），八张样板 `docs/design-samples/sample-aftercare-*.png`（字节数与 SHA-256 已逐一核对一致，并已逐张打开确认）。

## Allowed paths

- `docs/design-samples/sample-aftercare-*.png`（八张证据样板原样入仓）
- `plans/262-aftercare-visual-align-contract.md`、`plans/262-aftercare-visual-align.md`
- `shoppilot-gateway/src/main/resources/static/index.html`（首页）
- `frontend-buyer/src/App.vue`、`frontend-buyer/src/components/{TopBar,StoreCard,LoginGate,ChatThread,Composer,SideActivity,ServiceCard,OrderCard}.vue`、`frontend-buyer/src/styles/base.css`
- `frontend-workspace/src/App.vue`、`frontend-workspace/src/components/{TopBar,SideNav,QueueView,RefundsView,ConversationsView,KnowledgeView,QualityView}.vue`、`frontend-workspace/src/styles/base.css`
- `shoppilot-gateway/src/main/resources/static/workspace/` 与 `buyer/`（仅正常重建的 bundle）
- `docs/visual-align-262/`（核对表、截图、并排图、走查日志）

## Acceptance criteria

1. 八页逐页对齐「版式规格（逐页写死）」与共性 1–6；不删页、不删模块（21 模块入口全部保留可达）、不改信息架构（买家+坐席双入口、工单队列认领制、渠道会话只读留痕、无起草步骤、观测台折叠层级、状态板一板两态）。
2. 视觉口径：暖纸 `#f5f2ec`、暖墨外壳 `#232723`、印章绿 `#146b55`、衬线标题；不引入与契约无关的新依赖；演示数据不进生产路径。
3. **PR #38 隔离**：不改后端 API/状态机/审批闸/自动发送/记忆服务；不删除或弱化 `frontend-workspace/src/App.vue` 的会话记忆状态与事件接线，不删除或弱化 `frontend-workspace/src/components/ConversationsView.vue` 的记忆卡、槽位、删除确认及其行为。对话记忆卡按呈现层样式融入渠道会话页，实测摘要、槽位、来源标注、接管后状态与删除确认仍在。
4. 八页 1280×800 首屏真实运行页面截图 + 样板/实现并排图，逐项核对表；主流程真实走查，console error 与 page error 为 0，覆盖弱网/空态/折叠展开/两态/权限边界。

## Verification commands

- `npm --prefix frontend-buyer run typecheck && npm --prefix frontend-buyer run test && npm --prefix frontend-buyer run build`
- `npm --prefix frontend-workspace run typecheck && npm --prefix frontend-workspace run test && npm --prefix frontend-workspace run build`
- `.\mvnw.cmd -B -ntp verify`（JVM 全量，含 money_path/退款门禁）
- `pwsh -NoProfile -File scripts/check-ps-syntax.ps1`（若改 PowerShell 脚本）
- `git diff --check` 与 `git status --short`

## Forbidden

- 不合并、不发布、不部署；不合并 PR #38；不 rebase 用户工作。
- 不改后端 Java、API、状态机、审批闸、自动发送、测试断言或阈值；不删测试、不跳测试、不关 lint/typecheck。
- 不新增起草/拟稿确认、受控边界三档面板、会话 inbox 主列表、系统核验消息形态。
- 不宣称最终验收通过；最终验收由独立 Codex 新会话与 Shing 完成。

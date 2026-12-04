# S1 ShopPilot 工作台统一反馈层

## 背景
工作台六个视图把成功/失败都渲染成页面流里的普通 note 段落，无 aria-live、不自动消退、可能不在动作视口内（QueueView:193、RefundsView:56、KnowledgeView:131 等）。退款放行后卡片消失，确认信息却在页首。

## Allowed paths（仅这些文件可改）
- frontend-workspace/src/App.vue
- frontend-workspace/src/components/FeedbackLayer.vue（新增）
- frontend-workspace/src/components/FeedbackLayer.test.ts（新增）
- frontend-workspace/src/components/QueueView.vue
- frontend-workspace/src/components/RefundsView.vue
- frontend-workspace/src/components/KnowledgeView.vue
- frontend-workspace/src/components/ChannelsView.vue
- frontend-workspace/src/components/ConversationsView.vue
- frontend-workspace/src/components/QualityView.vue
- frontend-workspace/src/styles/（仅新增反馈层相关样式）
- plans/design-s1-feedback.md（新增，本契约冻结版）

## Acceptance criteria
AC1 六视图的成功/失败反馈统一走 App.vue 挂载的反馈层，固定在视口内（fixed/sticky），不再依赖页面流位置。
AC2 成功 4–6s 自动消退；错误保留到用户关闭或下一次动作；成功 role="status"，错误 role="alert"。
AC3 反馈文案与现有行为保持不变；不新增接口调用。
AC4 单元测试覆盖：成功自动消退、错误不消退、aria 角色正确、关闭按钮可用。
AC5 typecheck、build、现有测试全绿。

## Verification commands
- cd frontend-workspace && npm run test
- cd frontend-workspace && npm run typecheck
- cd frontend-workspace && npm run build

## Forbidden
- 改后端/API、frontend-buyer、frontend-shared、设计语言 token（配色/字体/圆角/间距体系）。
- 引入新依赖、改无关视图、伪造成功/失败状态。

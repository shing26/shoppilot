# Item 262 · Aftercare 视觉对齐 · 逐项核对表

- 基线：`origin/main` @ `931bd8f720b47f4a4632a442eacdf06e23a46b2e`（PR #38 已并入）
- 分支：`shing26/acva-visual-align-262`
- 实现 HEAD：以本 PR 最新提交为准（本表随实现提交一同入库；最终 SHA 见 PR head 与交付 report）
- 唯一版式事实源：`plans/262-aftercare-visual-align-contract.md`
- 样板：`docs/design-samples/sample-aftercare-*.png`（8 张，逐张打开核对；原图 1281×801，实现截图 1280×800）
- 本地栈：gateway `:8082`、biz-mock `:8091`、ticket `:8092`、Redis `:17379`、Qdrant `:17333`、ES `:19300`、embedding `:8110`
- 演示数据：`docs/visual-align-262/seed_aftercare_demo.py`（仅走本地公开/演示 API，不写生产路径）

## 证据索引

| 证据 | 路径 |
| --- | --- |
| 八页并排图（样板左 / 实现右） | `docs/visual-align-262/side-by-side-{home,buyer,queue,refunds,conversations,knowledge,quality,state}.png` |
| 实现首屏截图（1280×800） | `docs/visual-align-262/shots/impl-{home,buyer,queue,refunds,conversations,knowledge,quality}.png` |
| 状态板两态原始截图 | `docs/visual-align-262/shots/state-buyer-login.png`、`state-agent-403.png`、`impl-state.png` |
| 首屏捕获日志（console/page error） | `docs/visual-align-262/capture-log.json`（errors=0） |
| 主流程走查日志 | `docs/visual-align-262/walkthrough-log.json`（31/31 PASS，errors=0） |
| 走查截图 | `docs/visual-align-262/walkthrough/walk-*.png` |
| JVM 全量验证日志 | `docs/visual-align-262/mvn-verify.log` |

## 共性 1–6

| 条款 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 1 暖纸 `#f5f2ec`、暖墨外壳 `#232723`、印章绿 teal、衬线标题 | PASS | 八页实现截图；`frontend-shared` 令牌与各页 `base.css` |
| 2 双入口收敛；观测台为维护者折叠入口，不内嵌坐席台 | PASS | `shots/impl-home.png`、`walkthrough/walk-home-tools.png`；首页 `#maintainer-tools` 默认折叠，展开可见运行时观测台/平台控制台/widget |
| 3 坐席台主体是工单队列认领制（六队列、领取/释放/结单、SLA、生命周期、转人工上下文），不是会话 inbox | PASS | `shots/impl-queue.png`、`walkthrough/walk-queue-resolved.png`；渠道会话只读留痕，需人工已落工单 |
| 4 暖墨左栏三组菜单 + 计数角标 + 底部店铺/自动刷新/capabilities 注记；顶栏演示坐席/店铺 chip/刷新/改口令/退出 | PASS | 八页工作台截图；`SideNav.vue`、`TopBar.vue` |
| 5 数字口径：只上屏真实读数/演示数据形态；演示数据不进生产；无真实字段显示空态 | PASS | 队列 25/17/0/0、退款待审 1、知识待复核 1、质量 APPLY_REFUND 等均为本地真实 API 读数；空态见 `walk-queue-empty.png`、`walk-conversations-empty.png` |
| 6 买家无 transcript、坐席有转人工上下文；买家执行步骤标签与引用 chip 保留 | PASS | `shots/impl-buyer.png`（引用 chips + 执行步骤 + 有用/没用/转人工）；`shots/impl-conversations.png`（对话留痕） |

## 逐页核对

### 1. 首页（`sample-aftercare-home.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 顶栏 AC 标 + Aftercare 售后服务工作台；右侧网关就绪 chip | PASS | `shots/impl-home.png` |
| 上区左栏：眉题、衬线大标题、说明、主按钮「进入买家服务」+ 次入口「坐席工作台 →」、身份注记 | PASS | 同上 |
| 上区右栏：「一张工单怎么走完」五节点链路示例卡 + 流程示例注记 | PASS | 同上 |
| 下区「产品入口 · 买家端与坐席台」：左宽卡买家服务（四店铺两列 chip）；右卡坐席工作台（说明 + 准入/动作/边界 + 深色按钮） | PASS | 同上；为在 1280×800 首屏完整露出按钮，移除了右卡底部额外说明行（样板无此行） |
| 页尾维护者工具折叠行：运行时观测台 / 平台运营控制台 / 嵌入式客服 widget | PASS | `walkthrough/walk-home-tools.png`；默认折叠，展开可见 |

### 2. 买家服务（`sample-aftercare-buyer.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 顶栏 AC 标 + Aftercare 买家服务；账号名 + 体验买家 chip + 退出 | PASS | `shots/impl-buyer.png` |
| 店铺条卡：店标/店名/在线 chip/店铺说明；右侧本店保障与退换取件口径 | PASS | 同上 |
| 主区左栏：在线客服眉题、大标题、说明、帮助分类 chips、买家气泡、执行步骤、回答卡（要点 + 引用 chips）、有用/没用/转人工、输入条 | PASS | 同上；引用 chips 默认可见，完整引用列表仍可展开；「转人工」复用既有提问链路 |
| 右栏：订单/工单切换条（带计数）、最近订单卡、售后进度卡（三节点）、服务范围卡 | PASS | 同上 |
| 买家登录门（状态板左半）：AC 标 + 买家服务 + 在线 chip、标题、说明、一键体验买家、账号/口令/登录 | PASS | `shots/state-buyer-login.png`（`?store=T001&guest=0` 实跑） |

### 3. 坐席工作台 · 工单队列（`sample-aftercare-queue.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 外壳见共性 4；左栏「工单队列」高亮带计数 | PASS | `shots/impl-queue.png` |
| 四指标条：当前队列（大数字 + 待审退款 + 去审核）/ 待处理 / 处理中 / 已超时（红色） | PASS | 同上 |
| 筛选行：队列下拉 + 来源下拉 + 搜索框 + 张数；下注记行 | PASS | 同上 |
| 左栏工单列表卡：计数 chip、优先级点/标签、时间、标题、类型/队列、状态 chip、分配人、截断工单号、选中左绿边 | PASS | 同上 |
| 右栏详情卡：眉题 + 状态 chip、工单号大标题、类型/队列/时间、复制完整工单号、买家原始诉求、领取/释放/处理完成按钮行、署名注记、生命周期与工单信息并排 | PASS | 同上；`walkthrough/walk-queue-resolved.png` 验证领取→结单与结单结论 |
| 空态 | PASS | `walkthrough/walk-queue-empty.png`（搜索无结果） |

### 4. 退款审核（`sample-aftercare-refunds.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：退款审核 + 涉资动作先过人工门禁；待审计数 chip | PASS | `shots/impl-refunds.png` |
| 四步流程条：客服发起 → 待人工审核（当前）→ 放行/驳回 → 结果回买家 | PASS | 同上 |
| 左栏待审退款卡：计数、资金标签/时间/标题/金额大字/关联工单/待审核 chip | PASS | 同上 |
| 今日已处理（已驳回/已放行行 + 原因） | PASS（有披露） | `walkthrough/walk-refund-approved.png`、`walk-refund-rejected.png` 显示真实 UI 放行/驳回回执；首屏截图为会话初始态，尚无本次会话回执（见偏差 4） |
| 底部注记：放行与驳回都留痕、金额以核验为准 | PASS | `shots/impl-refunds.png` |
| 右栏审核详情卡：眉题 + 待审核 chip、订单·金额大标题、类型/时间/关联工单、查看工单、核验事实四行、审核意见必填文本域、放行退款/驳回按钮行、署名注记、审核记录 | PASS | 同上；空意见被拦见 `walkthrough/walk-refund-gate.png` |

### 5. 渠道会话（`sample-aftercare-conversations.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：渠道会话 + 各渠道买家会话留痕，需人工的已落工单；会话计数 chip | PASS | `shots/impl-conversations.png` |
| 筛选行：渠道下拉 + 状态下拉 + 搜索框 | PASS | 同上；通知/提示音/刷新保留在标题行右侧，不删功能 |
| 左栏会话列表卡：计数、渠道·店铺/时间/标题/去向说明/状态 chip、选中左绿边、只读留痕注记、去工单队列按钮 | PASS | 同上；未读角标已移入时间行，不再与时间重叠 |
| 右栏会话详情卡：渠道会话眉题 + 状态 chip、订单·去向大标题、渠道·店铺·时间、对话留痕框（买家/客服/系统）、关联工单卡、会话信息四列 | PASS | 同上 |
| 会话记忆卡（PR #38 隔离面）：摘要、槽位、来源标注、接管后状态、删除确认 | PASS | `walkthrough/walk-conversation-memory.png`：摘要「较早对话…」、槽位「订单号 90001 / 买家自述」、删除确认文案与确认/取消按钮、接管后回复框；`walkthrough-log.json` 中 `conversation.memory-*` 全 PASS |
| 空态 | PASS | `walkthrough/walk-conversations-empty.png` |

### 6. 知识飞轮（`sample-aftercare-knowledge.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：知识飞轮 + 买家点踩的回答，进复核、附稿、发布后生效；待复核计数 chip | PASS | `shots/impl-knowledge.png` |
| 五步流程条：点踩 → 复核 → 附稿 → 发布 → 生效 | PASS | 同上 |
| 左栏待复核卡（计数、问题行、状态 chip、点踩缺口说明/来源店铺、选中左绿边） | PASS | 同上；支持点击切换详情 |
| 左栏最近生效（已生效问题 + 说明 + chip） | PASS | 同上 |
| 右栏知识复核详情卡：眉题 + 复核 chip、问题大标题、点踩来源说明、原回答/点踩原因框、闭环记录 | PASS | 同上 |
| 附稿框（发布后生效的新口径）、依据条款、发布并生效/退回重写、署名与生效注记 | PASS（有披露） | 附稿表单与修订发布面板在详情卡下方独立成卡，未内嵌进详情卡（见偏差 2）；`walkthrough/walk-knowledge-filed.png`、`walk-knowledge-published.png` 验证复核→附稿→提交→发布生效 |

### 7. 编排质量（`sample-aftercare-quality.png`，第二梯队）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：编排质量 + 只读旁路报表；刷新报表主按钮 | PASS | `shots/impl-quality.png` |
| 口径条：Handoff/工具风险/摩擦模式来自本进程累计；坐席动作来自审计流最近 15 分钟 | PASS | 同上 |
| 四指标卡：请求/降级、Handoff 允许/拒绝、决策耗时、上下文丢失 | PASS | 同上 |
| 中区双卡：Blocked 原因分布 + 摩擦模式（含 same/cross 口径注记） | PASS | 同上 |
| 下区双卡：工具风险面（工具/风险/HITL/角色/次数）+ 最近坐席动作（审计流 15 分钟 chip） | PASS（有披露） | 同上；工具风险真实出现 APPLY_REFUND / MONEY_WRITE / 是 / AFTER_SALES；最近坐席动作按现有 API 的聚合计数展示并映射中文动作名（见偏差 3） |
| 只读，无干预按钮 | PASS | `walkthrough-log.json` 中 `quality.readonly` PASS |

### 8. 状态板（`sample-aftercare-state.png`，第二梯队，一板两态）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 左半买家登录门：AC 标 + 买家服务 + 在线 chip、标题、说明、办理类先核验、一键体验买家、演示注记、分隔线、账号/口令/登录、登录后可见范围注记 | PASS | `shots/state-buyer-login.png`（640×800 实跑） |
| 右半坐席无权拒绝态：暖墨外壳 + 三组菜单 + 当前「运营」高亮 + 底部 capabilities 注记；主区拒绝卡（警示圆标 → 这个账号不能访问「运营」→ 边界说明 → 返回工单队列 → 换账号）；卡下注记「买家的 403 与坐席的 403 不是同一句话」 | PASS（有披露） | `shots/state-agent-403.png`（640×800 实跑，`?view=operations` 深链保留拒绝态）；640 宽下侧栏按既有响应式规则折叠为顶部三列导航（见偏差 1） |
| 两态分别实跑截图拼同一构图，不拆成两页、不只验一态 | PASS | `shots/impl-state.png`（左 640 买家登录门 + 右 640 坐席 403）；`side-by-side-state.png` |
| 买家 403 与坐席 403 不同文案 | PASS | `walkthrough-log.json`：`permission.agent-403`（UI「这个账号不能访问「运营」」）与 `permission.buyer-403`（API 403 `role.denied`「该端点需要运维凭证或坐席/管理员账号」）均 PASS |

## 主流程走查（`walkthrough-log.json`）

- 31 项检查全部 PASS，`console.error` / `pageerror` = 0。
- 覆盖：首页双入口 + 维护者折叠展开；买家登录门、空态欢迎、提问、引用 chips、有用、转人工落工单、弱网加载态（CDP 700ms 延迟）；工单队列空态、领取、结单；退款审核空意见拦截、放行、驳回；渠道会话记忆卡/槽位/来源标注/接管后状态/删除确认/空态；知识飞轮复核、附稿、提交、发布生效；编排质量刷新、工具风险、审计动作、只读；坐席运营 403、买家 ops 403、买家读记忆 403。
- 说明：`queue.resolve` 首次脚本按「已完成」断言，实际状态标签为「已处理完成」；已修正断言并用 `verify_queue_resolve.py` 对同一真实页面复核通过（见 `walkthrough-log.json` 中该项 detail）。

## 验证结果

| 命令 | 结果 |
| --- | --- |
| `npm --prefix frontend-buyer run typecheck` | PASS |
| `npm --prefix frontend-buyer run test` | 10 files / 102 tests passed |
| `npm --prefix frontend-buyer run build` | PASS（bundle 已重建） |
| `npm --prefix frontend-workspace run typecheck` | PASS |
| `npm --prefix frontend-workspace run test` | 16 files / 99 tests passed |
| `npm --prefix frontend-workspace run build` | PASS（bundle 已重建） |
| `.\mvnw.cmd -B -ntp verify` | BUILD SUCCESS；JVM 测试 1161 通过 / 0 失败 / 0 错误 / 0 跳过（tool-api 26、biz-mock 174、gateway 910、ticket 51） |
| `git diff --check` | 见最终 report |

## 已披露偏差 / 未解决项

1. **状态板右半响应式**：样板右半在 640 宽仍画桌面侧栏；实现按既有 `max-width: 960px` 规则把侧栏折叠为顶部三列导航。两态均为真实运行页面，已按同一构图拼板；未为截图改动响应式规则。
2. **知识页附稿/发布位置**：样板把附稿框、依据条款、发布并生效/退回重写内嵌在右栏详情卡；实现保留既有「附稿」与「修订与发布」独立面板（位于详情卡下方），全部动作与信息不删，仅版式位置不同。
3. **编排质量最近坐席动作**：现有质量 API 的 `audit.actions` 是 15 分钟聚合计数，没有逐条事件时间；实现按聚合计数展示并映射中文动作名，不伪造「坐席 · 相对时间」。
4. **退款页今日已处理**：现有退款能力只提供待审列表，没有「今日已处理」列表 API；页面沿用既有「本次会话回执」语义。首屏截图为会话初始态（尚无回执），真实 UI 放行/驳回回执见走查截图。
5. **渠道会话提示文案**：`CHANNEL_INBOX_HINT` 仍含「收件箱」字样（既有测试断言该常量）；标题副标题已按契约写「各渠道买家会话留痕，需人工的已落工单」。未改测试断言。
6. **样板尺寸**：八张样板原图为 1281×801（含 1px 边），实现截图为 1280×800；并排图按原图尺寸拼接（2561×801）。
7. **首页右卡说明行**：为在 1280×800 首屏完整露出「进入坐席工作台 →」按钮，移除了样板没有的额外说明行；页脚「演示数据」标注保留。
8. **未宣称最终验收通过**：最终验收由独立 Codex 新会话与 Shing 完成；本 PR 未经 Shing 批准不合并。




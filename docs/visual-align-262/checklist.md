# Item 262 · Aftercare 视觉对齐 · 逐项核对表（P1 修复后）

- 基线：`origin/main` @ `931bd8f720b47f4a4632a442eacdf06e23a46b2e`（PR #38 已并入）
- 分支：`shing26/acva-visual-align-262`
- 实现 HEAD：以 PR #39 最新提交为准（最终 SHA 见 PR head 与交付 report）
- 唯一版式事实源：`plans/262-aftercare-visual-align-contract.md`
- 样板：`docs/design-samples/sample-aftercare-*.png`（8 张，逐张打开核对；原图 1281×801，实现 1280×800）
- 本轮运行数据：`runId = r1223205813`（本地隔离栈：gateway `:8082`、biz-mock `:8091`、ticket `:8092`、Redis `:17379`、Qdrant `:17333`、ES `:19300`、embedding `:8110`）
- 演示数据：`docs/visual-align-262/seed_aftercare_demo.py`（只走本地公开/演示 API，不写生产路径；`seed-summary.json` 为本轮 run 记录）
- 最终验收声明：本表为**实现方证据与自核**，不宣称最终验收通过；最终验收由独立 Codex 新会话与 Shing 完成。**未经 Shing 批准不合并。**

## 证据索引

| 证据 | 路径 |
| --- | --- |
| 八页并排图（样板左 / 实现右，1280×800 首屏） | `docs/visual-align-262/side-by-side-{home,buyer,queue,refunds,conversations,knowledge,quality,state}.png` |
| 实现首屏截图（1280×800） | `docs/visual-align-262/shots/impl-{home,buyer,queue,refunds,conversations,knowledge,quality,state}.png` |
| 状态板两半裁图（来自 1280×800 实拍） | `docs/visual-align-262/shots/state-buyer-login.png`、`state-agent-403.png` |
| 首屏捕获日志（37 项检查 + 矩形 + console/page error） | `docs/visual-align-262/capture-log.json`（37/37 PASS，errors=0） |
| 主流程走查日志（58 项检查 + console/page error） | `docs/visual-align-262/walkthrough-log.json`（58/58 PASS，errors=0） |
| 走查截图 | `docs/visual-align-262/walkthrough/walk-*.png`（含 `walk-state-board.png`、`walk-conversation-takeover.png`、`walk-knowledge-published.png`） |
| 八页实拍脚本 | `docs/visual-align-262/capture_evidence.py`、`compose_side_by_side.py` |
| 主流程走查脚本 | `docs/visual-align-262/walkthrough.py` |
| JVM 全量验证日志 | `docs/visual-align-262/mvn-verify.log`（本轮 BUILD SUCCESS） |

## 六项 P1 修复逐项核对

| P1 | 修复实现 | 实测证据 |
| --- | --- | --- |
| 1 渠道会话关联工单卡 / 已落工单永不渲染 | 纯前端 `frontend-workspace/src/lib/conversation.ts`：优先用会话 `linkedTicketId`，否则从消息/系统留痕提取真实工单号并与 `allTickets` 匹配；匹配到真实工单才渲染「关联工单」卡，并由会话/工单状态推导「已落工单」；未改后端/API，也不伪造数据 | `capture-log.json`：`conversations.linked-ticket-first-screen`（`.linked-ticket` y=417.67 h=75.78，首屏内）、`conversations.linked-ticket-real`（真实工单 `#T…42905-19`）、`conversations.status-chip-landed`；`walkthrough-log.json`：`conversation.linked-card-present`、`conversation.linked-ticket-card`、`conversation.status-landed` 均 PASS |
| 2 会话信息订单列显示 customerId、去向硬编码 | `resolveLinkedTicket` + `extractOrderNo` 从会话消息/查询中取真实订单号（如 `90002`）；`conversationDestination` 按是否已落工单/会话状态计算去向（转人工队列 / 网页会话等）；标题行与「会话信息」四列共用同一计算结果 | `capture-log.json`：`conversations.facts-order-not-customer`（`订单 90002`，非 `C001`）、`conversations.facts-order-destination`（渠道 网页访客 / 店铺 T001 / 订单 90002 / 去向 转人工队列）、`conversations.order-in-headline`、`conversations.destination-derived`；`walkthrough-log.json`：`conversation.facts-order-destination`、`conversation.headline-real-order` PASS |
| 3 状态板缺板题行；右半 403 外壳缺运营高亮与 capabilities 注记 | 新增 `frontend-workspace/src/components/StateBoardView.vue`：一板 1280×800 两态（左买家登录门 + 右暖墨外壳 403）；板题行「状态板 + 买家登录门 · 坐席无权拒绝态 + 演示数据」；右半复用 `SideNav` 并传完整 capabilities（含 `operations`），当前「运营」高亮，底部显示店铺/自动刷新/capabilities 注记；真实 403 由 `api.ts: probeOperationsBoundary()` 实测 `operations/summary` 得到（HTTP 403 · `role.denied` · 该功能需要管理员账号）；窄视口下外壳侧栏仍保持三组竖排菜单，不折叠掉运营高亮与注记 | `capture-log.json`：`state.board-title-line`、`state.buyer-gate-left`、`state.operations-highlighted`（`['运营']`）、`state.capabilities-note`、`state.shell-side-nav-visible`（x=651 y=99.39 w=176 h=707.61）、`state.real-403-proof`（`后端实测：HTTP 403 · role.denied · 该功能需要管理员账号`）、`state.denied-title`、`state.denied-note` 全部 PASS；`walkthrough-log.json`：`state.*` 与 `permission.*` 全部 PASS |
| 4 首页维护者折叠行、买家服务范围、退款审核记录/底部注记、渠道会话信息/关联工单首屏被裁 | 仅调整呈现层密度：`static/index.html` 首页、`frontend-buyer` 右栏（`ServiceCard.vue`/`SideActivity.vue`/`StoreCard.vue`）、`RefundsView.vue`、`ConversationsView.vue`；未删模块、未删 #38 记忆卡 | `capture-log.json` 实测矩形见下表，全部满足 `y + height ≤ 800`；`home.maintainer-tools-collapsed`、`buyer.service-card-first-screen`、`refunds.queue-note-first-screen`、`refunds.review-record-first-screen`、`conversations.linked-ticket-first-screen`、`conversations.facts-first-screen`、`conversations.memory-card-preserved` 全部 PASS |
| 5 编排质量工具风险面直出 `MONEY_WRITE`/`READ_ONLY`/`AFTER_SALES` | 新增 `frontend-workspace/src/lib/quality.ts`：风险映射 `READ_ONLY/LOW → 低`、`LOW_RISK_WRITE/MED → 中`、`MONEY_WRITE/IRREVERSIBLE_WRITE/HIGH → 高`；角色映射 `AFTER_SALES → 坐席`、`PRE_SALES → 售前`、`BUYER → 买家`、`ADMIN → 管理员`、`SYSTEM → 系统` 等；另将 6 个真实工具枚举映射为人类可读名（订单查询 / 物流查询 / 修改收货地址 / 退款申请 / 退款资格校验 / 退款提案）；未知内部枚举回落 `—`，不直出 | `capture-log.json`：`quality.risk-chips-human`（`['低', '高']`）、`quality.no-internal-enums`（`[]`）；`walkthrough-log.json`：`quality.tool-risk`、`quality.risk-human`、`quality.no-internal-enums`、`quality.audit`、`quality.readonly` 全部 PASS；`QualityView.test.ts` 与 `quality.test.ts` 断言不直出内部枚举 |
| 6 知识飞轮右栏详情卡缺原回答框、缺口红字、依据条款 chips，附稿与发布不在详情卡首屏 | `KnowledgeView.vue` 按 6-3 重组右栏详情卡：问题/来源 → 原回答框（点踩对象）→ 缺口红字 → 附稿框（待发布草稿）→ 依据条款 chips → 发布并生效 / 退回重写 → 署名与生效注记 → 闭环记录；保留既有复核、给这条附稿、提交草稿、发布确认、退回、闭环流程与测试 | `capture-log.json`：`knowledge.original-answer-box`、`knowledge.gap-red-line`、`knowledge.clause-chips`（5 个）、`knowledge.draft-in-detail`、`knowledge.publish-in-first-screen`（y=587.19 h=31.19）、`knowledge.closed-loop-visible`（y=650.88 h=85.69）；`walkthrough-log.json`：`knowledge.detail-*`、`knowledge.review`、`knowledge.file`、`knowledge.publish` 全部 PASS |
| 附加 文案冲突：`CHANNEL_INBOX_HINT` 含「收件箱」 | `frontend-workspace/src/lib/channel.ts` 将提示语改为「各渠道买家会话留痕，需人工的已落工单」口径；同步更新 `channel.test.ts` 断言（断言改为新口径，未弱化/删除） | 17 项 `channel.test.ts` 通过；`shots/impl-conversations.png` 顶部副标题与 `walkthrough/walk-conversation-takeover.png` 显示新口径 |

### 首屏可见性实测（1280×800）

| 页面 / 区块 | 选择器 | y | 高度 | 底部 | 结论 |
| --- | --- | --- | --- | --- | --- |
| 首页 维护者工具折叠行 | `#maintainer-tools` | 667.17 | 43.09 | 710.26 | 首屏内 |
| 买家服务 服务范围卡 | `.service-card` | 605.03 | 107.97 | 713.00 | 首屏内 |
| 退款审核 底部注记 | `.queue-note` | 643.75 | 27.59 | 671.34 | 首屏内 |
| 退款审核 审核记录 | `.review-record` | 614.77 | 56.58 | 671.35 | 首屏内 |
| 渠道会话 关联工单卡 | `.linked-ticket` | 417.67 | 75.78 | 493.45 | 首屏内 |
| 渠道会话 会话信息四列 | `.conv-facts` | 498.45 | 40.39 | 538.84 | 首屏内 |
| 渠道会话 #38 记忆卡 | `.memory-card` | 543.84 | 208.19 | 752.03 | 首屏内（完整保留） |
| 知识飞轮 详情卡动作行 | `.detail-actions` | 587.19 | 31.19 | 618.38 | 首屏内 |
| 知识飞轮 闭环记录 | `.close-loop` | 650.88 | 85.69 | 736.57 | 首屏内 |
| 状态板 板题行 / 外壳 | `.board-head` / `.board-shell` | 14.00 / 52.39 | 26.39 / 729.61 | 40.39 / 782.00 | 首屏内，一板两态完整可见 |

## 共性 1–6

| 条款 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 1 暖纸 `#f5f2ec`、暖墨外壳 `#232723`、印章绿 teal、衬线标题 | PASS | 八页 `shots/impl-*.png`；`frontend-shared` 令牌与各页 `base.css` |
| 2 双入口收敛；观测台为维护者折叠入口，不内嵌坐席台 | PASS | `shots/impl-home.png`、`walkthrough/walk-home-tools.png`；`#maintainer-tools` 默认折叠，展开显示运行时观测台 / 平台运营控制台 / 嵌入式客服 widget |
| 3 坐席台主体是工单队列领取制（六队列、领取/释放/结单、SLA、生命周期、转人工上下文），不是会话 inbox；渠道会话与工单队列并列、只读留痕 | PASS | `shots/impl-queue.png`、`shots/impl-conversations.png`、`walkthrough/walk-queue-resolved.png`；`walkthrough-log.json`：`queue.*`、`conversation.*` 全 PASS |
| 4 暖墨左栏三组菜单 + 计数角标 + 底部店铺/自动刷新/capabilities 注记；顶栏演示坐席/店铺 chip/刷新/改口令/退出 | PASS | 八页工作台截图；`SideNav.vue`、`TopBar.vue`；状态板右半外壳同款并带运营高亮与 capabilities 注记 |
| 5 数字口径：只上屏真实读数/演示数据形态；演示数据不进生产；无真实字段显示空态，不编造 | PASS | 队列/退款/知识/质量均为本地真实 API 读数；空态见 `walk-queue-empty.png`、`walk-conversations-empty.png`；质量页无阻塞时显示真实空态「还没有被拒绝的 Handoff」 |
| 6 买家无 transcript、坐席有转人工上下文；买家执行步骤标签与引用 chip 保留 | PASS | `shots/impl-buyer.png`（4 引用 chips + 执行步骤 + 有用/没用/转人工）；`shots/impl-conversations.png`（对话留痕与关联工单） |

## 逐页核对

### 1. 首页（`sample-aftercare-home.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 顶栏 AC 标 + Aftercare 售后服务工作台；右侧网关就绪 chip | PASS | `shots/impl-home.png` |
| 上区左栏：眉题、衬线大标题、说明、主按钮「进入买家服务」+ 次入口「坐席工作台 →」、身份注记 | PASS | 同上 |
| 上区右栏：「一张工单怎么走完」五节点链路示例卡 + 流程示例注记 | PASS | 同上 |
| 下区「产品入口 · 买家端与坐席台」：左宽卡买家服务（四店铺两列 chip）；右卡坐席工作台（说明 + 准入 + 深色按钮） | PASS | 同上 |
| 页尾维护者工具折叠行：运行时观测台 / 平台运营控制台 / 嵌入式客服 widget | PASS | 首屏 y=667.17～710.26；`walkthrough/walk-home-tools.png` 展开验证 |

### 2. 买家服务（`sample-aftercare-buyer.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 顶栏 AC 标 + Aftercare 买家服务；账号名 + 体验买家 chip + 退出 | PASS | `shots/impl-buyer.png` |
| 店铺条卡：店标/店名/在线 chip/店铺说明；右侧本店保障与退换取件口径 | PASS | 同上 |
| 主区左栏：在线客服眉题、大标题、说明、帮助分类 chips、买家气泡、执行步骤、回答卡（要点 + 引用 chips）、有用/没用/转人工、输入条 | PASS | 同上；`walkthrough-log.json`：`buyer.*` 全 PASS |
| 右栏：订单/工单切换条、最近订单卡、售后进度卡（三节点）、服务范围卡 | PASS | 服务范围卡 y=605.03～713.00，首屏完整可见 |
| 弱网加载态 | PASS | `walkthrough/walk-buyer-weak-network.png`（CDP 700ms/200kbps 下出现加载态且不崩溃） |

### 3. 坐席工作台 · 工单队列（`sample-aftercare-queue.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 外壳见共性 4；左栏「工单队列」高亮带计数 | PASS | `shots/impl-queue.png` |
| 四指标条：当前队列 / 待处理 / 处理中 / 已超时（红色） | PASS | 同上 |
| 筛选行：队列下拉 + 来源下拉 + 搜索框 + 张数；下注记行 | PASS | 同上 |
| 左栏工单列表卡：计数 chip、优先级、时间、标题、类型/队列、状态 chip、分配人、截断工单号、选中左绿边 | PASS | 同上 |
| 右栏详情卡：眉题 + 状态 chip、工单号大标题、类型/队列/时间、复制完整工单号、买家原始诉求、领取/释放/处理完成、署名注记、生命周期与工单信息并排 | PASS | 同上；`walkthrough/walk-queue-resolved.png` 验证领取→结单 |
| 空态 | PASS | `walkthrough/walk-queue-empty.png`（搜索无结果） |

### 4. 退款审核（`sample-aftercare-refunds.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：退款审核 + 涉资动作先过人工门禁；待审计数 chip | PASS | `shots/impl-refunds.png` |
| 四步流程条：客服发起 → 待人工审核（当前）→ 放行/驳回 → 结果回买家 | PASS | 同上 |
| 左栏待审退款卡：计数、资金标签/时间/标题/金额大字/关联工单/待审核 chip | PASS | 同上 |
| 今日已处理（已放行/已驳回行 + 原因） | PASS（有 API 披露） | 现有后端无已处理列表 API；页面以「本次会话回执」如实展示，不伪造今日历史；`walkthrough/walk-refund-approved.png`、`walk-refund-rejected.png` 验证真实放行/驳回回执 |
| 底部注记：放行与驳回都留痕、金额以核验为准 | PASS | `shots/impl-refunds.png`，`.queue-note` y=643.75～671.34 |
| 右栏审核详情卡：眉题 + 待审核 chip、订单·金额大标题、类型/时间/关联工单、查看工单、核验事实四行、审核意见必填、放行/驳回、署名注记、审核记录 | PASS | 同上；空意见被拦见 `walk-refund-gate.png`；`.review-record` y=614.77～671.35 |
| 审核意见必填门禁 + 放行/驳回 | PASS | `walkthrough-log.json`：`refund.note-required`、`refund.approve`、`refund.reject-note-required`、`refund.reject` 全 PASS |

### 5. 渠道会话（`sample-aftercare-conversations.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：渠道会话 + 各渠道买家会话留痕，需人工的已落工单；会话计数 chip | PASS | `shots/impl-conversations.png` |
| 筛选行：渠道下拉 + 状态下拉 + 搜索框 | PASS | 同上；通知/提示音/刷新保留在标题行右侧 |
| 左栏会话列表卡：计数、渠道·店铺/时间/标题/去向说明/状态 chip、选中左绿边、只读留痕注记、去工单队列按钮 | PASS | 同上 |
| 右栏会话详情卡：渠道会话眉题 + 状态 chip、订单·去向大标题、渠道·店铺·时间、对话留痕框、**关联工单卡**、**会话信息四列（真实订单号/派生去向）** | PASS | 关联工单卡 y=417.67～493.45；会话信息 y=498.45～538.84；真实工单 `#T…42905-19`、订单 `90002`、去向 `转人工队列`；`walkthrough-log.json` 对应项全 PASS |
| 会话记忆卡（PR #38 隔离面）：摘要、槽位、来源标注、接管后状态、删除确认 | PASS | `shots/impl-conversations.png`（5 槽位 + 业务查询来源 + 摘要）；`walkthrough/walk-conversation-memory.png`、`walk-conversation-takeover.png`；`conversation.memory-*` 全 PASS，删除后 API 返回 `deleted:true, status:DELETED` |
| 空态 | PASS | `walkthrough/walk-conversations-empty.png` |

### 6. 知识飞轮（`sample-aftercare-knowledge.png`）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：知识飞轮 + 说明；待复核计数 chip | PASS | `shots/impl-knowledge.png` |
| 五步流程条：点踩 → 复核 → 附稿 → 发布 → 生效 | PASS | 同上 |
| 左栏待复核卡（问题行、状态 chip、点踩来源/缺口说明、选中左绿边）与已复核/附稿、最近生效区 | PASS | 同上 |
| 右栏详情卡：问题大标题、点踩来源、**原回答框（点踩对象）**、**缺口红字**、**附稿框**、**依据条款 chips**、**发布并生效 / 退回重写**、署名注记、**闭环记录** | PASS（有 API 披露） | `shots/impl-knowledge.png`；原回答框 y=308.05、附稿框 y=395.83、条款 chips y=536.00、动作行 y=587.19、闭环记录 y=650.88→736.57，均在首屏内 |
| 复核 → 附稿 → 提交 → 发布生效（纪元推进） | PASS | `walkthrough/walk-knowledge-filed.png`、`walk-knowledge-published.png`；`walkthrough-log.json`：`knowledge.review`、`knowledge.file`、`knowledge.publish` PASS |

### 7. 编排质量（`sample-aftercare-quality.png`，第二梯队）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 标题行：编排质量 + 只读旁路报表；刷新报表主按钮 | PASS | `shots/impl-quality.png` |
| 口径条：Handoff/工具风险/摩擦模式来自本进程累计；坐席动作来自审计流最近 15 分钟 | PASS | 同上 |
| 四指标卡：请求/降级、Handoff 允许/拒绝、决策耗时、上下文丢失 | PASS | 同上 |
| 中区双卡：Blocked 原因分布 + 摩擦模式（含 same/cross 口径注记） | PASS | 同上；无阻塞时显示真实空态 |
| 下区双卡：工具风险面（工具/风险/HITL/角色/次数）+ 最近坐席动作（审计流 15 分钟 chip） | PASS（有聚合 API 披露） | `shots/impl-quality.png`：工具列 `退款申请 / 订单查询 / 物流查询`，风险 `高/低/低`，角色 `坐席`；页面无 `MONEY_WRITE`/`READ_ONLY`/`AFTER_SALES` 等内部枚举；最近坐席动作按现有 15 分钟聚合计数展示并映射中文动作名，不伪造时间 |
| 只读，无干预按钮 | PASS | `walkthrough-log.json`：`quality.readonly` PASS |

### 8. 状态板（`sample-aftercare-state.png`，第二梯队，一板两态）

| 契约项 | 结果 | 证据 / 说明 |
| --- | --- | --- |
| 板题行：状态板 +「买家登录门 · 坐席无权拒绝态」+ 演示数据 chip | PASS | `shots/impl-state.png` / `walk-state-board.png`；`.board-head` y=14.00 h=26.39 |
| 左半买家登录门：AC 标 + 买家服务 + 在线 chip、标题、说明、办理类先核验、一键体验买家、演示注记、分隔线、账号/口令/登录、登录后可见范围注记 | PASS | `shots/impl-state.png` 左半；`walk-state-board.png` |
| 右半坐席无权拒绝态：暖墨外壳 + 三组菜单（工作/知识与观测/运营）+ 当前「运营」高亮 + 底部 capabilities 注记；拒绝卡（警示圆标 → 这个账号不能访问「运营」→ 边界说明 → 返回工单队列 → 换账号）；卡下注记「买家的 403 与坐席的 403 不是同一句话」 | PASS | `shots/impl-state.png` 右半；`state.operations-highlighted=['运营']`、`state.capabilities-note`、`state.real-403-proof` 均 PASS；外壳 `.side-nav` 176px 竖排，窄视口覆盖样式保持三组菜单与注记不折叠 |
| 真实 403 回执 | PASS | 页面显示 `后端实测：HTTP 403 · role.denied · 该功能需要管理员账号`（由 `probeOperationsBoundary()` 真实请求 `operations/summary` 得到） |
| 两态同构图、不拆两页、不只验一态 | PASS | `shots/impl-state.png` 为单页 1280×800 一板两态实拍；`side-by-side-state.png` 与样板同尺寸并排 |
| 买家 403 与坐席 403 不同文案 | PASS | `walkthrough-log.json`：`permission.agent-operations-403`（`role.denied` / 该功能需要管理员账号）、`permission.buyer-403`（该端点需要运维凭证或坐席/管理员账号）、`permission.buyer-memory-403` 均 PASS |

## 主流程走查（`walkthrough-log.json`，58/58 PASS）

- **58 项检查全部 PASS，`console.error` / `pageerror` = 0。**
- 覆盖：首页双入口 + 维护者折叠/展开；买家登录门、空态欢迎、提问、4 引用 chips、执行步骤、有用、转人工落工单、弱网加载态；工单队列空态、领取、结单；退款审核空意见门禁、放行、驳回（另一条真实待审退款）；渠道会话关联工单卡、真实订单/去向、记忆卡 5 槽位/来源标注、接管（释放回助手 + 回复框）、回复回执、释放、删除确认弹窗 → 取消 → 确认删除 → 已删除态、空态；知识飞轮详情卡原回答/缺口红字/条款 chips/发布按钮，复核 → 附稿 → 提交 → 发布生效；编排质量工具风险/角色/工具名人类可读、无内部枚举、只读；状态板板题/运营高亮/capabilities/真实 403；坐席 `?view=operations` 403 不跳走、买家 ops 403、买家读记忆 403、记忆删除 API `deleted:true`。
- 涉资动作（退款放行/驳回）只在本机隔离演示栈的演示订单（90001 / 90002）上执行，未写生产路径。

## 验证结果

| 命令 | 结果 |
| --- | --- |
| `npm --prefix frontend-buyer run typecheck` | PASS（exit 0） |
| `npm --prefix frontend-buyer run test` | **10 files / 102 passed / 0 failed** |
| `npm --prefix frontend-buyer run build` | PASS（`index-B4C9uVyC.js`、`index-CN65yAkU.css`） |
| `npm --prefix frontend-workspace run typecheck` | PASS（exit 0） |
| `npm --prefix frontend-workspace run test` | **20 files / 124 passed / 0 failed** |
| `npm --prefix frontend-workspace run build` | PASS（`index-xgjhABZt.js`、`index-CicEA4Qs.css`） |
| `.\mvnw.cmd -B -ntp verify` | **BUILD SUCCESS**；JVM 测试 **1161 通过 / 0 失败 / 0 错误 / 0 跳过**（tool-api 26、biz-mock 174、gateway 910、ticket 51），日志 `mvn-verify.log` |
| 八页实拍 `capture_evidence.py` | **37/37 checks PASS**，`consoleErrorCount=0`、`pageErrorCount=0`，`capture-log.json` |
| 主流程走查 `walkthrough.py` | **58/58 checks PASS**，errors=0，`walkthrough-log.json` |
| `git diff --check` | exit 0（已排除两处预存 CRLF wrapper 噪声文件） |

## 已披露偏差 / API 限制

1. **渠道会话 `handoffTicketId` 恒 null（后端既有事实）**：`GET /api/v1/support/ops/channel-conversations` 返回的 `handoffTicketId` 全为 null（`ChannelConversationStore` 只读，全仓无写入点）。按硬边界未改后端；实现改为纯前端关联：从会话消息/系统留痕提取真实工单号（如 `T…`）或读取 `linkedTicketId`，再与登录时拉取的真实 `allTickets` 匹配。匹配不到时不伪造关联工单卡/已落工单状态。
2. **知识「原回答」正文 API 缺失**：`/feedback/review-queue` 的 `FeedbackItem` 不含原回答正文；详情卡仍保留「原回答（点踩对象）」框，并如实注明「复核队列 API 未返回原回答正文，这里不编造原回答；点踩记录与缺口如下。」，同时用真实 `reason` 渲染缺口红字。
3. **知识依据条款 `ruleIds` 为不透明哈希**：API 只返回 64 位规则 ID，没有可读条款名；chips 显示「规则 · 短 ID」并带完整 ID 的 title，不伪造条款标题。
4. **编排质量口径与聚合**：工具风险与 Blocked/摩擦为进程内累计指标，刚重启 gateway 且无阻塞时显示真实空态；最近坐席动作只有 15 分钟聚合计数，无逐条时间，页面明确标注「审计流 15 分钟」，不伪造「坐席 · 相对时间」。
5. **退款「今日已处理」**：后端仅提供待审列表，没有今日已处理列表 API；页面显示「本次会话回执」，初始首屏为空态，真实放行/驳回后出现回执（走查截图）。
6. **状态板真实 403 与 console 洁净**：预期 403 通过一次性 Blob Worker 发起真实请求（`probeOperationsBoundary`），页面显示真实 HTTP 403 / `role.denied` / 后端文案，同时避免浏览器把预期 403 记为 `console.error`，保证走查 errors=0。
7. **样板 vs 实现尺寸**：样板原图 1281×801（含 1px 边），实现截图 1280×800；并排图按左样板（1281×801）+ 右实现（1280×800）拼接。
8. **演示数据累计**：本地隔离栈跨多次 run 累积真实工单/会话/修订，故页面上真实计数大于样板（例如工单队列 48、会话 20、修订 12）；均为真实 API 读数，不改数字口径。
9. **首页右卡额外说明行**：为让维护者工具行进入首屏，移除了样板没有的右卡说明行；准入/动作与深色按钮均保留。
10. **未宣称最终验收通过**：最终验收由独立 Codex 新会话与 Shing 完成；本 PR 未经 Shing 批准不合并、不发布、不部署。

## PR #38 边界核对

- 无 `*.java` / 后端 / API / 记忆服务 / 状态机 / 审批闸 / 自动发送改动；`git diff --name-only -- '*.java'` 为空。
- `frontend-workspace/src/App.vue` 中与 memory 相关的增删行为 0 行（仅保留 `resetConversationMemory()` 上下文；新增 `allTickets` 仅用于前端关联工单）。
- `ConversationsView.vue` 完整保留 #38 记忆卡（摘要、status、刷新、槽位、来源标注、删除确认/取消/确认删除/已删除态、`memoryNote`）与事件接线；`ConversationsView.memory.test.ts` 2 项与 `ConversationsView.test.ts` 7 项通过。
- 实跑走查验证记忆卡摘要、5 槽位、业务查询来源、接管后状态、删除确认取消/确认、`deleted:true, status:DELETED` 全部 PASS。

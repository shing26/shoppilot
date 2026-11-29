# 票 245：内部试用包（脚本 / 反馈表 / 问题模板）

Round: 64（试用准备，不占第三波）
ADR: 0091（内部试用就绪）
Status: done（2026-11-30；四件套入库；10 条脚本 dry-run 可达；买家端 14/14、坐席端 30/30）
Claimed by: Codex　Blocked by: 无
契约：无（只加文档与试用脚本；不改业务代码、判据、阈值、gold 或分母）

## 目标

把「能演示」推进到「别人能连续用」：给 2–3 名内部体验者一份不需要读代码、
不需要拿令牌的 90 分钟试用包，并让 P0/P1 有统一的落单口径。

完成线仍是 ADR 0091 的「内部试用就绪」，不是生产上线。

## 交付物

| 文件 | 内容 |
| --- | --- |
| [`docs/trial/README.md`](../../docs/trial/README.md) | 起栈、角色、时间盒、复位、判定与已知边界 |
| [`docs/trial/trial-script.md`](../../docs/trial/trial-script.md) | T01–T10：登录、政策、订单、退款受理、坐席放行/驳回、幂等、隔离、降级 |
| [`docs/trial/feedback-form.md`](../../docs/trial/feedback-form.md) | 逐场景记录表、五个复盘问题、协调人汇总 |
| [`docs/trial/issue-template.md`](../../docs/trial/issue-template.md) | P0/P1/P2 分级与问题单模板 |

## Dry-run 证据（2026-11-30，`main` `4d10062`，`local` 档，网关 8082）

| 项 | 实测 |
| --- | --- |
| 买家端 UI | `node scripts/verify-buyer.mjs` **14/14 PASS，exit 0**；含登录、店名、我的工单、跨买家隔离、窄屏与页面异常 |
| 坐席端 UI | `node scripts/verify-workspace.mjs` **30/30 PASS，exit 0**；含队列、领取、结单、点踩复核、附稿发布、窄屏与 console error |
| T01 | `demo-login` T001/T002 均返回 `BUYER`（演示买家）；店名与订单差异由买家端 14/14 覆盖 |
| T02 | 问「七天无理由怎么退」答「本店十五天」，引用 5 条知识；本店规则见 `knowledge/return-07-shop-t001-window.md` |
| T03 | 90001 查得「已支付、未发货」；物流查询为 `STATE_NOT_ALLOWED`，不编造轨迹 |
| T04 | 5 次重置重跑：3 次派发（`PENDING_REVIEW`），2 次 `TOOL_ROUNDS_EXHAUSTED` + 可查工单；未观察到谎报已退款 |
| T05/T06 UI | Playwright 实点：退款 #13、199.00 元、订单 90001、原因「买家主观原因」；点「放行」→ 二次确认 → 「已放行」；订单详情 `RELEASED` / `PAYMENT_CHANNEL`；0 console error |
| T07 UI | Playwright 实点：90002 点「驳回」→ 二次确认 → 「已驳回」；详情 `REJECTED` / `PAYMENT_CHANNEL`；0 console error |
| T08 | `pwsh -NoProfile -File scripts/verify-idempotency.ps1` **exit 0**；`duplicate_submit emitted : True`、`exactly one refund row : True` |
| T09 | T002 买家查 90001：订单详情 **404**；plan `NOT_FOUND`；回答「未在本店找到」 |
| T10 | 注入 `LLM_TIMEOUT`：降级原因 + 工单 `T1795988778930-3`，买家「我的工单」可查；90001 仍 `PAID`、`refundReview` 为空；正文不称已办理 |

## 边界与未达成

1. **local 3B 派发不稳定**：2026-11-30 实测退款诉求 5 次里 3 次派发、
   2 次 `TOOL_ROUNDS_EXHAUSTED`。`scripts/verify-refund-approval.ps1` 只断言
   正常路径，因此当天 0/2 次通过；这不是闸门回归，而是模型边界。
   ADR 0091 已接受「可降级 + 工单」，试用脚本要求如实记录、复位重试；
   连续两次降级时用协调人兜底建单继续坐席侧，兜底不计入 T04 PASS。
2. **退款 UI 的 dry-run 用了兜底建单**：T05/T06/T07 的 Playwright 点击是在
   `POST /api/tools/applyRefund` 种出一张待审核退款后做的，为的是绕开模型
   派发方差；买家侧从聊天到受理的路径由 T04 的 5 次实测覆盖。
3. **没有外部试用者**：本票只证明「包可用、步骤可达」，不证明「试用结论已成立」。
   真正的 2–3 人连续试用与第 7 天复盘仍是下一步。
4. **未跑全量 29 步活体矩阵**：本票按试用准备范围只跑与 T01–T10 直接相关的
   UI 门禁、幂等门禁与退款链路探针。

## Handoff notes

- 下一步：按 `docs/trial/README.md` 的 90 分钟流程约 2–3 名内部体验者
  （至少 1 名买家角色、1 名坐席角色），每天 15 分钟 triage。
- 第 7 天按 ADR 0091 五条复盘；只有出现「需要看板/长期指标」或
  「政策词表覆盖不足」的具体证据，才开 242/243。
- 原始反馈可能含个人信息，不入库；只把汇总、P0/P1 与证据指针写进 tracker。
- 三个现场追问：① 连续两次降级时体验者是否仍相信系统「没有办成」？
  ② 放行后买家读回是否还把「放行」误解成「到账」？③ 坐席是否能在 30 秒内
  找到 90001 的退款原因与审批工单？

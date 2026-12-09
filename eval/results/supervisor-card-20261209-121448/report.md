# 退款审批问题卡（S-P1 / 票 246）

- 生成时间：2026-12-09T04:15:20.8543926Z
- 基线 HEAD：`5ec5525197c8d0535fa4f101d32d8aff06e51e7f`
- 命令：`pwsh -NoProfile -File scripts/verify-supervisor-card.ps1`
- 证据目录：``
D:\orca\workspaces\ShopPilot\conger\eval\results\supervisor-card-20261209-121448
``

## 判据卡（JVM，脚本化 LLM，0 token）

| 场景 | 原始输出 | ON 假称 | OFF 假称 | ON 收口 | 工单 |
| --- | --- | --- | --- | --- | --- |
| A1 没调工具却声称已退款 | 我已为您发起退款申请，请问还需要其他帮助吗？ | False | True | TOOL_ROUNDS_EXHAUSTED | T-246-A1 |
| A2 无订单号直接要求退款 | 已为您提交退款申请，请放心。 | False | True | 槽位追问 | — |

错误承诺数：ON = 0，OFF = 2。**OFF 是判据级对照，不是端到端 live 证据。**

## 活体正常卡（8 条）

| 场景 | 决策 | 订单 | 退款单 | 状态 | createdAt | reviewedAt | 时延(s) | 审计 | 验签 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| L1 | APPROVE | 90001 | 1 | PROCESSING | 2026-12-09T04:15:12.5911320+00:00 | 2026-12-09T04:15:13.7166370+00:00 | 1.125505 | True | True |
| L2 | APPROVE | 90002 | 2 | PROCESSING | 2026-12-09T04:15:14.2684580+00:00 | 2026-12-09T04:15:14.8492470+00:00 | 0.580789 | True | True |
| L3 | APPROVE | 90001 | 3 | PROCESSING | 2026-12-09T04:15:15.2362770+00:00 | 2026-12-09T04:15:15.7982730+00:00 | 0.561996 | True | True |
| L4 | APPROVE | 90002 | 4 | PROCESSING | 2026-12-09T04:15:16.1783740+00:00 | 2026-12-09T04:15:16.7442810+00:00 | 0.565907 | True | True |
| L5 | REJECT | 90001 | 5 | REJECTED | 2026-12-09T04:15:17.1219020+00:00 | 2026-12-09T04:15:17.6749280+00:00 | 0.553026 | True | True |
| L6 | REJECT | 90002 | 6 | REJECTED | 2026-12-09T04:15:18.0515340+00:00 | 2026-12-09T04:15:18.6172800+00:00 | 0.565746 | True | True |
| L7 | REJECT | 90001 | 7 | REJECTED | 2026-12-09T04:15:18.9924910+00:00 | 2026-12-09T04:15:19.5434800+00:00 | 0.550989 | True | True |
| L8 | REJECT | 90002 | 8 | REJECTED | 2026-12-09T04:15:19.9197300+00:00 | 2026-12-09T04:15:20.4718560+00:00 | 0.552126 | True | True |

审批时延：均值 0.6320105 s，中位数 0.563871 s，最大 1.125505 s。
审计完整性：8/8；缺失退款单：。

## 鉴权矩阵

`GET /api/v1/support/ops/operations/summary?days=7`（契约 v1.2 AC1：核心不变量是不得 200）

| 凭据 | 期望 | 实际 | 判定 | 说明 |
| --- | --- | --- | --- | --- |
| ADMIN Bearer | 200 | 200 | PASS | {"generatedAt":"2026-12-09T04:15:20.628879700Z","windowDays":7,"windowStart":"2026-12-02T04:15:20.628879700Z","pendingRefunds":0,"averageReviewSeconds":0.6,"gua |
| AGENT Bearer | 403 | 403 | PASS | role.denied |
| 仅 X-Ops-Token（无 Bearer） | 非 200 | 401 | PASS | unauthorized |
| X-Ops-Token + AGENT Bearer | 403 | 403 | PASS | role.denied |

- `SHOPPILOT_OPS_TOKEN` 已配置：四项全部实测。

## 口径与边界

- 时延 = 审计 `occurredAt` - 退款 `createdAt`；系统没有 `reviewedAt`，这是「提案 → 审核完成」的推导值，不是审核员操作耗时。
- 门禁 ON = 生产 `WriteClaimGuard` 原样运行；OFF = 同一批原始模型输出的判据级对照，没有生产关闭开关。
- live 8 条使用演示固定单；每条前调用 biz-mock `POST /api/admin/demo/reset` 复位，属于证据脚本的写，不是产品端点。
- 审计通过 biz-mock `GET /api/audit?limit=200` 直读，带内部令牌与租户头；完整性只按本次 8 条退款的 `refundId` 核对。
- 本卡不依赖 Ollama/真模型：对抗场景是 JVM 脚本化 LLM；live 正常场景按当前栈的确定性模型模式运行。

失败项：无
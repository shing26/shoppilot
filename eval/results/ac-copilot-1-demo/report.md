# AC-COPILOT-1 演示证据：接管出草稿+引用 → 人工决策 → 审计核查

- 生成时间：2026-12-24T05:12:59
- 环境：`http://127.0.0.1:18082`（本分支 jar，偏移端口；Redis/Qdrant/ES/Ollama 复用本机）
- 租户/买家：`T001` / `C001`；种子订单 `90001`（合成演示数据）

## 三路径与降级

- 采纳：`web:accopilot-20261224051258-adopt`；草稿长度 119；引用 6 条（政策 4 / 订单事实 2）；接管后无自动发送；reply 200；审计 `copilot.draft.adopted` 1 条（脱敏）。
- 修改：`web:accopilot-20261224051258-modify`；草稿长度 118；引用 6 条；编辑后长度 127；reply 200；审计 `copilot.draft.modified` 1 条（脱敏）。
- 拒绝：`web:accopilot-20261224051258-reject`；草稿长度 118；引用 6 条；reject-draft 200 且未发送；审计 `copilot.draft.rejected` 1 条（脱敏）。
- 降级：`web:accopilot-20261224051258-degraded`；接管 200；`degraded=true`、原因 `NO_BUYER_MESSAGE`；草稿/草稿标识/引用均为空。
- 采纳率（按 `action` 统计三路径）：1/3 = 0.3333。

## 隔离与脱敏

- 跨租户（T002 坐席访问 T001 会话）：takeover/reply/rejectDraft = {'takeover': 404, 'reply': 404, 'rejectDraft': 404}；T002 审计查询返回 0 行。
- 买家侧访问 ops 通道会话：detail=403、list=403。
- 审计 detail 仅含 conversation / draftId / decision / citationCount；断言不含回复正文、编辑后正文或摘要文本。

## 引用出处

- POLICY: ruleId=`5f20671cf80f96943f2c2b526ecfe08dfb5cb8bcf9bfbbfc86e65957d15a5e0f`，heading=`安装预约时效（B14-SP 演示 20261213-134339） > 安装预约时效`，doc=`rev-KR1797140672765-3`，source=`HybridRetriever`
- POLICY: ruleId=`338d3533dc17e4401ed015836a9b177bae66463c621be3fdcf6c0c1abb601d63`，heading=`破损理赔时效（B14-SP 演示 20261213-133603） > 破损理赔时效`，doc=`rev-KR1797140171346-0`，source=`HybridRetriever`
- POLICY: ruleId=`8704684e3fae76b223016de8820dbe49f81ad35ea5a3ee0c3bafd64cbeb5146b`，heading=`安装预约时效（B14-SP 演示 20261213-133603） > 安装预约时效`，doc=`rev-KR1797140221010-1`，source=`HybridRetriever`
- POLICY: ruleId=`d57990d7410075467f692e6f6864dcf7fd63a2674a0c69d1776807d94b7f33b5`，heading=`破损理赔时效（B14-SP 演示 20261213-134339） > 破损理赔时效`，doc=`rev-KR1797140622111-2`，source=`HybridRetriever`
- ORDER_FACT: orderNo=`90001`，field=`status`，value=`PAID`，source=`queryOrderDetail`
- ORDER_FACT: orderNo=`90001`，field=`amountFen`，value=`19900`，source=`queryOrderDetail`

## 浏览器证据（工作台）

- 截图：[`workspace-copilot-draft.png`](workspace-copilot-draft.png)
- 截图：[`workspace-copilot-rejected.png`](workspace-copilot-rejected.png)
- 接管后草稿填入编辑框长度 108；接管后页面坐席消息数 0（未自动发送）；点击「不采用草稿」后编辑框清空 = True；UI 拒绝审计行 1 条。

## 复跑方式

```powershell
# 本分支栈需以独立端口启动并注入 SHOPPILOT_IDENTITY_DEMO_PASSWORD / SHOPPILOT_OPS_TOKEN；
# 或对已就绪栈直接运行：
python eval/results/ac-copilot-1-demo/run_demo.py --base http://127.0.0.1:18082
```

脚本只使用仓库合成演示数据；口令/令牌不写入证据。完整机器可读结果见 `demo-evidence.json`。

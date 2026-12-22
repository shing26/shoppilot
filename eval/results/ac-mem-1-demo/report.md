# AC-MEM-1 演示证据：22 轮买家进线 → 坐席接管 → 会话记忆可见

- 生成时间：2026-12-22T21:41:40
- 会话：`web:acmem-demo-20261222213853`（租户 `T001` / 买家 `C001`）
- 买家轮次：22（含末段转人工请求）
- 记忆状态：`ACTIVE`；删除标记：`False`
- 坐席接管后状态：`坐席接管`
- 接管前后会话状态：`BOT/None` → `AGENT/agent`

## 关键证据

- 截图：[`workspace-memory-before-takeover.png`](workspace-memory-before-takeover.png)
- 截图：[`workspace-memory-takeover.png`](workspace-memory-takeover.png)
- 截图：[`workspace-memory-panel.png`](workspace-memory-panel.png)

## 会话记忆快照（摘要 + 结构化槽位）

- 摘要：订单号为90001，金额19900元，当前状态为已支付，属于生鲜果蔬类，服务保障为“生鲜保证”。收货地址为：浙江省杭州市西湖区文三路1号，收件人为138****1234。
- 槽位：
  - `orderNo` = `90001`（source=business_query, trusted=True）
  - `orderStatus` = `PAID`（source=business_query, trusted=True）
  - `amountFen` = `19900`（source=business_query, trusted=True）
  - `address` = `浙江省杭州市西湖区 文三路 1 号（138****1234）`（source=business_query, trusted=True）

## 复跑方式

```powershell
python logs/_acmem_launch.py launch
python eval/results/ac-mem-1-demo/run_demo.py --base http://127.0.0.1:8082
```

脚本只使用仓库合成演示数据与 `.env` 中的本机演示口令，不把口令写入证据；
完整逐轮记录见 `demo-evidence.json`。

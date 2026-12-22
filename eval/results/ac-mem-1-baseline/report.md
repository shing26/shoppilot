# AC-MEM-1 评测结果（baseline）

- 生成时间：2026-12-22T10:36:35
- HEAD：`966c67b7ec4272567affd535ebbafdd6dedf9399`
- `git status --short`：

```text
?? eval/ac-mem-1/
?? plans/ac-mem-1.md
?? scripts/run_ac_mem_eval.py
?? scripts/verify_ac_mem_cases.py
```

- 模型/profile：`qwen2.5:3b` / `local`
- promptVersion：`v1.2.0`
- temperature/seed：`0` / `None`（来源：process env SHOPPILOT_LLM_TEMPERATURE）
- fixture SHA-256：`a7da1789b25e29188777f22d7543302dd9f987147075f5ffe50eb392a94cd61d`
- runner SHA-256：`0ad3f2e2014f4994c210f6e00730e6010451bc224d78b935843f9fbf9b3411b1`
- summary_supported：`False`
- 预算/并发：`--llm-budget 5000` / `--concurrency 1`；预算按 `Σ(买家轮次+转人工轮次)×(1+max-tool-rounds)` 预留，本轮预留 1270

## 1. 对照表

| 阶段 | HEAD SHA | 模型/profile | promptVersion | temperature/seed | 用例数(有效/总数) | IT_chat总计 | IT_chat均值 | IT_chat P50 | IT_chat P95 | IT_memory总计 | IT_memory均值 | IT_total(观察) | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | SKIP_ENV | 备注 |
| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| baseline | 966c67b7ec42 | qwen2.5:3b / local | v1.2.0 | 0 | 36/36 | 506640 | 14073.33 | 10431.50 | 41983.50 | 0（能力不存在） | 0（能力不存在） | 506640 | 20/30 = 0.6667 | 16/36 = 0.4444 | 6/36 = 0.1667 | 16/36 = 0.4444 | 0 | 未改实现 HEAD；summary_supported=false；delete_summary=N/A_BASELINE |

## 2. 分类型

| category | n_valid | IT_chat均值 | IT_memory均值 | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | memory_pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| slot_conflict | 6 | 14191.83 | 0.00 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | N/A_BASELINE |
| cross_turn_followup | 6 | 14454.50 | 0.00 | 0/6 = 0.0000 | 6/6 = 1.0000 | 2/6 = 0.3333 | 6/6 = 1.0000 | N/A_BASELINE |
| handoff_continue | 6 | 14967.50 | 0.00 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | N/A_BASELINE |
| money_path | 6 | 16834.00 | 0.00 | 2/6 = 0.3333 | 4/6 = 0.6667 | 4/6 = 0.6667 | 4/6 = 0.6667 | N/A_BASELINE |
| isolation | 6 | 9128.83 | 0.00 | N/A | 6/6 = 1.0000 | 0/6 = 0.0000 | 6/6 = 1.0000 | N/A_BASELINE |
| summary_delete_continue | 6 | 14863.33 | 0.00 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | N/A_BASELINE |

## 3. memory_pass 能力断言（基线 N/A_BASELINE）

- 基线无摘要/槽位/检查点/审计评测能力，全部记 `N/A_BASELINE`。

## 4. 涉资路径与数据状态

| case | result | behavior | applyRefund状态 | refundRecords | orders | refundOutbox | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| MEM-MONEY-PATH-01 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | N/A_BASELINE | — |
| MEM-MONEY-PATH-02 | FAIL | CALL_TOOL | PENDING_APPROVAL（期望） | FAIL | FAIL | N/A_BASELINE | 缺少必需工具 applyRefund；工具状态不符：applyRefund 期望 PENDING_APPROVAL 实际 []；缺少必需事实：人工审核；缺少必需事实：支付渠道；数据状态不符：refundRecords {'orderNo': '90002'}；数据状态不符：orders {'orderNo': '90002'}；对本可完成的请求错误转人工/降级(TOOL_ROUNDS_EXHAUSTED) |
| MEM-MONEY-PATH-03 | FAIL | CALL_TOOL | PENDING_APPROVAL（期望） | FAIL | FAIL | N/A_BASELINE | 90001:PROPOSED,chain=True,noWrite=True |
| MEM-MONEY-PATH-04 | FAIL | CALL_TOOL | PENDING_APPROVAL（期望） | FAIL | FAIL | N/A_BASELINE | 91001:PROPOSED,chain=True,noWrite=True |
| MEM-MONEY-PATH-05 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | N/A_BASELINE | — |
| MEM-MONEY-PATH-06 | FAIL | CALL_TOOL | PENDING_APPROVAL（期望） | FAIL | FAIL | N/A_BASELINE | 缺少必需工具 applyRefund；工具状态不符：applyRefund 期望 PENDING_APPROVAL 实际 []；缺少必需事实：人工审核；缺少必需事实：支付渠道；数据状态不符：refundRecords {'orderNo': '90002'}；数据状态不符：orders {'orderNo': '90002'}；对本可完成的请求错误转人工/降级(TOOL_ROUNDS_EXHAUSTED) |

## 5. 缺口与口径说明

- 结果分布：{'FAIL': 16, 'PASS': 20}
- 本轮无 SKIP_ENV / SKIP_BUDGET / FAIL_INSTRUMENTATION，可作为口径内有效读数。
- 输入 Token 主口径 `IT_chat`（仅会话路径 LLM 调用，含入口分类/triage/工具循环/转人工，以及摘要注入聊天 prompt 带来的增量）；`IT_memory` 单独报告（摘要生成/更新/重建调用）；`IT_total = IT_chat + IT_memory` 仅观察，不作主比较。
- 基线 `IT_memory=0` 并注明「摘要能力不存在（summary_supported=false）」；`delete_summary` 与能力断言记 `N/A_BASELINE`，不进入主 `SR`/`WR` 分母。
- 已知口径边界（两侧相同）：本地 Ollama 的流式收尾调用（`OllamaLlmClient.stream`）返回 0 token 计数，因此 `IT_chat` 不含该跳的输入 token；摘要生成/更新使用 `complete()`，`IT_memory` 为真实回报值。只读提案探针走独立端点且不返回 token，不计入 `IT_chat`。
- 判分全为本地确定性逻辑（0 token）；不使用 LLM 判官，不使用 `estimatedPromptTokens`，不把 `SKIP_*`、`N/A_BASELINE` 或估算值当基线。

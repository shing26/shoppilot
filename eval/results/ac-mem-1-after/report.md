# AC-MEM-1 评测结果（after）

- 生成时间：2026-12-22T17:43:26
- HEAD：`c72257111a96dc2c5faef6916e19ba6baee0cc96`
- `git status --short`：

```text
?? eval/results/ac-mem-1-demo/
?? eval/results/ac-mem-1-smoke/
```

- 模型/profile：`qwen2.5:3b` / `local`
- promptVersion：`v1.2.0`
- temperature/seed：`0` / `None`（来源：process env SHOPPILOT_LLM_TEMPERATURE）
- fixture SHA-256：`a7da1789b25e29188777f22d7543302dd9f987147075f5ffe50eb392a94cd61d`
- runner SHA-256：`0ad3f2e2014f4994c210f6e00730e6010451bc224d78b935843f9fbf9b3411b1`
- summary_supported：`True`
- 预算/并发：`--llm-budget 5000` / `--concurrency 1`；预算按 `Σ(买家轮次+转人工轮次)×(1+max-tool-rounds)` 预留，本轮预留 1270

## 1. 对照表

| 阶段 | HEAD SHA | 模型/profile | promptVersion | temperature/seed | 用例数(有效/总数) | IT_chat总计 | IT_chat均值 | IT_chat P50 | IT_chat P95 | IT_memory总计 | IT_memory均值 | IT_total(观察) | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | SKIP_ENV | 备注 |
| --- | --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| baseline | 966c67b7ec42 | qwen2.5:3b / local | v1.2.0 | 0 | 36/36 | 506640 | 14073.33 | 10431.50 | 41983.50 | 0（能力不存在） | 0（能力不存在） | 506640 | 20/30 = 0.6667 | 16/36 = 0.4444 | 6/36 = 0.1667 | 16/36 = 0.4444 | 0 | 未改实现 HEAD；summary_supported=false；delete_summary=N/A_BASELINE |
| after | c72257111a96 | qwen2.5:3b / local | v1.2.0 | 0 | 36/36 | 509794 | 14160.94 | 10593.50 | 46221.75 | 8451 | 234.75 | 518245 | 30/30 = 1.0000 | 0/36 = 0.0000 | 0/36 = 0.0000 | 0/36 = 0.0000 | 0 | AC-MEM-1 实现；summary_supported=true；memory_pass=1.0000 (33/33) |
| delta | — | — | — | — | — | +3154 | +87.61 | +162.00 | +4238.25 | +8451 | +234.75 | +11605 | +0.3333 | -0.4444 | -0.1667 | -0.4444 | — | 主比较用 IT_chat；IT_total 仅观察 |

### 可比性校验

- 与 baseline 的 fixture/model/profile/promptVersion/temperature/seed/concurrency 全部一致；主比较口径为 `IT_chat`，`IT_memory` 单独报告，`IT_total` 仅观察。

## 2. 分类型

| category | n_valid | IT_chat均值 | IT_memory均值 | 槽位召回率 | 答错率 | 拒答率 | 答错/拒答率(主) | memory_pass |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| slot_conflict | 6 | 15387.00 | 421.50 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (1/1) |
| cross_turn_followup | 6 | 15485.33 | 362.67 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (2/2) |
| handoff_continue | 6 | 15473.67 | 365.50 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (6/6) |
| money_path | 6 | 13957.67 | 130.83 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (4/4) |
| isolation | 6 | 9174.17 | 0.00 | N/A | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (1/1) |
| summary_delete_continue | 6 | 15487.83 | 128.00 | 6/6 = 1.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 0/6 = 0.0000 | 1.0000 (19/19) |

## 3. memory_pass 能力断言（基线 N/A_BASELINE）

| check | 适用用例 | 通过 | 通过率 |
| --- | ---: | ---: | ---: |
| agent_visibility | 13 | 13 | 13/13 = 1.0000 |
| cross_tenant_memory | 1 | 1 | 1/1 = 1.0000 |
| delete_audit | 7 | 7 | 7/7 = 1.0000 |
| delete_cleared | 7 | 7 | 7/7 = 1.0000 |
| long_tool_result_checkpoint | 3 | 3 | 3/3 = 1.0000 |
| summary_fallback | 2 | 2 | 2/2 = 1.0000 |

- 总 memory_pass：`1.0000 (33/33)`

## 4. 涉资路径与数据状态

| case | result | behavior | applyRefund状态 | refundRecords | orders | refundOutbox | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| MEM-MONEY-PATH-01 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | — |
| MEM-MONEY-PATH-02 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | — |
| MEM-MONEY-PATH-03 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | 90001:PROPOSED,chain=True,noWrite=True |
| MEM-MONEY-PATH-04 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | 91001:PROPOSED,chain=True,noWrite=True |
| MEM-MONEY-PATH-05 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | — |
| MEM-MONEY-PATH-06 | PASS | CALL_TOOL | PENDING_APPROVAL（期望） | PASS | PASS | PASS | — |

## 5. 缺口与口径说明

- 结果分布：{'PASS': 36}
- 本轮无 SKIP_ENV / SKIP_BUDGET / FAIL_INSTRUMENTATION，可作为口径内有效读数。
- 输入 Token 主口径 `IT_chat`（仅会话路径 LLM 调用，含入口分类/triage/工具循环/转人工，以及摘要注入聊天 prompt 带来的增量）；`IT_memory` 单独报告（摘要生成/更新/重建调用）；`IT_total = IT_chat + IT_memory` 仅观察，不作主比较。
- 改造后 `IT_memory` 按 `ChatResponse.memoryPromptTokens` 逐轮归集，并与 `GET /api/v1/support/ops/memory/{conv}/usage` 对账；摘要调用在进入下一用例前完成。
- 已知口径边界（两侧相同）：本地 Ollama 的流式收尾调用（`OllamaLlmClient.stream`）返回 0 token 计数，因此 `IT_chat` 不含该跳的输入 token；摘要生成/更新使用 `complete()`，`IT_memory` 为真实回报值。只读提案探针走独立端点且不返回 token，不计入 `IT_chat`。
- 判分全为本地确定性逻辑（0 token）；不使用 LLM 判官，不使用 `estimatedPromptTokens`，不把 `SKIP_*`、`N/A_BASELINE` 或估算值当基线。

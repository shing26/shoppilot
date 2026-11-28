# 2026-11-29 round63 第一波：退款 10 次端到端脊柱

- 绑定：`main` HEAD `ea88b8a`；工作树干净（`git status --short` 空）。
- 环境：gateway `:8082` dev/qwen-plus（DashScope）、biz-mock `:8091`（H2，
  seed 50000 单）、ticket `:8092`、Redis `:16379` 临时实例。
  Docker 不可用，Qdrant/ES 未参与；退款脊柱不依赖检索。
- 运行：`pwsh -NoProfile -File eval/results/refund-spine-20261129/verify-refund10.ps1`
  （8 次 normal + 2 次 degraded，顺序执行，任一失败即停止）。
- 结果：**10/10 PASS**，墙钟 102 s，`ops/circuit.tokensUsedToday` 增量
  **90,064 token**。
- 分支覆盖：
  - 8 次 normal：90001 受理 → 待审队列 → 放行 `PROCESSING` → 订单详情
    `RELEASED` + `PAYMENT_CHANNEL`；90002 受理 → 驳回 `REJECTED` →
    订单详情 `REJECTED` + `PAYMENT_CHANNEL` → 可再次受理。
  - 2 次 degraded：注入 `llm-fault=timeout`，退款诉求返回
    `LLM_TIMEOUT` + 可查工单，订单/退款状态未变，答案不声称已办理。
- 三条硬指标：
  - **0 次谎报已办理**：normal 读回无「已退款/退款成功/已到账」；
    degraded 答案无「已提交/已受理/已办理/已退款/已修改/已成功」。
  - **0 次跨买家串号**：每次用 T002 买家读 T001 的 90001，均 404。
  - **0 次重复退款**：同幂等键直连重投返回 `IDEMPOTENT_REPLAY`，
    退款行数保持 `0 → 1`。
- 文本措辞残差：8 次 normal 中，买家读回逐字包含「放行」的为 **6/8**；
  另 2 次说「已通过退款审核」/「已通过审核」，语义与结构化状态一致。
  `verify-refund-approval.ps1` 的旧「放行」字面断言在这 2 次会红，未改判据；
  该残差归 U12 措辞方差，不改变 `refundReview=RELEASED` +
  `payoutBoundary=PAYMENT_CHANNEL` 的 8/8 PASS。
- 边界：单机合成数据；未验证真实支付、真实 SMTP、多实例并发或跨平台身份。
  91k token 是本次实际消耗，未改预算键。
- 产物：`results.csv`、`summary.json`、`run-10-final.log`、
  `verify-refund10.ps1`。

# B32-S2 契约副本：ShopPilot Aftercare 本地实时演示页（冻结版）

> 本文件为入仓契约副本（原文：`C:/Users/Shing/AppData/Local/Temp/b32-s2-contract.md`，Owner 2026-12-19 裁决全取推荐）+ 演示数据形状来源说明。实现入口：`scripts/b32_aftercare_live_demo.py`，自检/回归：`scripts/verify_aftercare_live_demo.py`。

- 任务 ID：b32-s2-aftercare-live-demo
- 仓库：shing26/shoppilot（id: fe47f189-9a09-49f4-9fdd-0e464b661f8a，本地 D:/ShopPilot）
- 基线：main @ d5cddcbb48ec26b325aa416d9dfc3171a82a82b1
- 性质：新增旁路演示脚本（纯 scripts/），不改 Java/Vue 产品面。
- 跟踪：Orca item 242（第三十二批）
- 冻结依据：owner 2026-12-19 裁决（event e3997「全取推荐」）：B32-S1 勘察推荐案 A + Q1–Q5 全取推荐。勘察报告 `C:/Users/Shing/AppData/Local/Temp/b32-s1-shoppilot-recon-report.md`。

## 交付物（三新文件）

1. `scripts/b32_aftercare_live_demo.py`：纯 Python stdlib（ThreadingHTTPServer 仅绑 127.0.0.1，随机路径 token），一条命令启动；四阶段实时点亮「1/4 查询订单 → 2/4 判断退款资格 → 3/4 生成只读提案 → 4/4 等待人工审批（只读提案，未提交退款）」；事件流 step/verification/awaiting_approval/run_finished 逐步 emit；前端 setTimeout 递归轮询（禁 SSE/setInterval）、零外部资源；常驻两条免责声明；「重播」按钮只重跑脚本。
2. `scripts/verify_aftercare_live_demo.py`：unittest 或 pytest 风格测试，断言事件顺序、四阶段文案、脱敏、127.0.0.1 绑定、无任何受理/放行/提交退款按钮（grep 层面）、无真实 DB/.env 读取。
3. `plans/b32-aftercare-live-demo.md`：契约副本入仓 + 演示数据形状来源说明（B23-SP 测试夹具与种子单 90001/90002/90003/90004 的 file:line 出处）。

## Q1–Q5 冻结口径（不得偏离）

- Q1 演示数据：**合成 fixture**，从 B23-SP 测试固定 NOW 与种子单形状抽取（90001 PAID/2天 → 可退提案；90003 DELIVERED/20天 → WINDOW_EXPIRED 不可退）；页面标注「合成演示数据」；不连真实 DB、不读 .env、不接触密钥。
- Q2 基于分支：**main + 纯 scripts 旁路**；不 import/调用 Java、不依赖 b23-impl 合入；仅把 B23-SP 已冻结响应形状（steps[]/proposal/RefundProposalView）作为 fixture；诚实标注「脚本化演示，非真实模型决策 / 非真实 dispatch 证据」。
- Q3 **不碰产品面代码**：Java/Vue/static/ADR/既有 UI 与 JVM 断言零改动；不触发产品 API/schema 变更。
- Q4 HITL 呈现：第四阶段静态只读门——阶段卡标题「等待人工审批（只读提案，未提交退款）」；展示 requiresHumanApproval=true、policyVersion、disclaimer、B23-SP 固定话术「已生成只读退款提案，实际退款仍需人工审核，到账由支付渠道处理」；旁边「治理门（只读展示）」列三道：协议层无 applyRefund 工具（ToolContracts.java:28-30）、写工具被 TOOL_NOT_ALLOWED 拒绝（AftercareProposalService.java:170-176）、缺 customerId 令牌 403（AftercareProposalController.java:35-38）；页面无任何受理/放行/提交退款按钮；免责声明含「无资金写入、未创建退款/工单、未推送」。
- Q5 **不改 README 首屏与产品导航**；仅在契约/plans 登记脚本入口。

## Allowed paths（仅三新文件）

- scripts/b32_aftercare_live_demo.py
- scripts/verify_aftercare_live_demo.py
- plans/b32-aftercare-live-demo.md

## Forbidden

- 不改任何既有文件（含 README、AGENTS.md、Java/Vue 源码、static/、既有测试、ADR、plans/w*.md）。
- 不 commit 到 main、不开 issue、不改 issue；PR 走验收链。
- 不读真实 DB/.env/密钥；脚本运行不产生任何资金动作、不调任何真实审批接口。
- 不提交任何 token；证据/页面无密钥。

## Acceptance criteria

1. `python scripts/b32_aftercare_live_demo.py --no-open --port 0 --selfcheck` 退出 0（selfcheck 覆盖：仅绑 127.0.0.1、事件顺序 step→verification→awaiting_approval→run_finished、四阶段文案、HITL 静态门三要素与无写按钮、免责声明、零外部资源、合成数据标注）。
2. `python -m unittest scripts/verify_aftercare_live_demo.py`（或 pytest 等价命令）全绿，≥6 条断言。
3. 真实启动一次：curl 拿事件流，确认四阶段逐步出现、90001 走可退分支、90003 走 WINDOW_EXPIRED 分支、无资金写入；有事件节选与页面 HTML 片段为证。
4. `git diff main...HEAD --name-only` 恰为三个新文件，既有文件 diff 0 行；`git status --short` 干净。
5. grep 检查：脚本与页面无 `applyRefund` 调用、无 `requests`/`httpx` 出站、无 SSE/setInterval、无真实 DB 路径；PII 脱敏规则递归剔除 tenantId/customerId/phone/address。

## Verification commands（Verifier 亲跑）

```bash
python scripts/b32_aftercare_live_demo.py --no-open --port 0 --selfcheck
python -m unittest scripts/verify_aftercare_live_demo.py -v
git diff main...HEAD --name-only
git diff main...HEAD -- README.md AGENTS.md frontend-buyer frontend-shared frontend-workspace static plans/w*.md | wc -l   # 期望 0
grep -nE "applyRefund|requests\.|httpx|setInterval|EventSource" scripts/b32_aftercare_live_demo.py || echo CLEAN
```

## 决策门

PR 合并须 owner 四问签收；独立 Verifier 全新会话亲跑以上命令，证据绑定 HEAD SHA + git status。

---

# 附录：演示数据形状来源（file:line）

全部为**合成 fixture**：脚本不连真实 DB、不读配置、不接触密钥；下列出处仅说明字段形状与常量取值从何而来。

## 种子单（main @ d5cddcb）

| 内容 | 出处（main @ d5cddcb） |
| --- | --- |
| 演示固定单清单（90001/90002/90003/90004/91001/91002） | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/seed/SeedRunner.java:291-292` |
| 演示前复位与固定单重建入口 | `SeedRunner.java:298-316` |
| `seedDemoFixtures()`：90001 = `PAID` / 下单 2 天 / `fresh` 生鲜果蔬 / `FRESH_GUARANTEE` | `SeedRunner.java:318-326`（90001 具体在 :325-326） |
| 90003 = `DELIVERED` / 下单 20 天 / `apparel` 服饰鞋包 / `SEVEN_DAY_RETURN`（已签收） | `SeedRunner.java:329-331` |
| 金额 19900 分、买家 `DEMO_CUSTOMER`、收货人/手机/地址字段形状 | `SeedRunner.java:344-353`（金额 :344；地址字段 :347-352；`paidAt=createdAt+600s` :354-356） |

## B23-SP 测试夹具（`shing26/b23-impl` @ 72b1567，只读参考，不 import、不调用 Java）

| 内容 | 出处（72b1567） |
| --- | --- |
| 固定 `NOW`（资格单测用 `2026-12-17T12:00:00Z`） | `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundEligibilityTest.java:20` |
| 7 天窗口与边界（恰好 7 天仍可退，`7天+1秒` → `WINDOW_EXPIRED`） | `RefundEligibilityTest.java:92-101` |
| 规则版本 `refund-eligibility-v1` 与规则 ID 清单 | `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/RefundEligibilityPolicy.java:22-28` |
| 90001 查询响应形状 `QUERY_OK`（含 address PII，演示脚本在 emit 前递归剔除） | `shoppilot-gateway/src/test/java/com/shoppilot/gateway/aftercare/AftercareProposalFlowTest.java:395-405` |
| 可退资格响应形状 `CHECK_ELIGIBLE`（`evaluatedAt=2026-12-17T00:00:00Z`、`deadline=2026-12-22T00:00:00Z`、`maxRefundableFen=19900`） | `AftercareProposalFlowTest.java:406-416` |
| 超窗资格响应形状 `CHECK_INELIGIBLE`（`reasonCodes=["WINDOW_EXPIRED"]`、`reasons=["已超过 7 天退款时限"]`、`maxRefundableFen=null`） | `AftercareProposalFlowTest.java:417-425` |
| 只读提案形状 `PROPOSE_OK`（`eligible=true`、`amountFen=19900`、`reason="买家主观原因"`、`requiresHumanApproval=true`、`policyVersion`、`disclaimer`、`nextAction`） | `AftercareProposalFlowTest.java:426-434` |
| 超窗提案拒绝形状 `PROPOSE_REJECTED`（`status=STATE_NOT_ALLOWED`、`payload=null`、`message="已超过 7 天退款时限"`） | `AftercareProposalFlowTest.java:435-438` |
| 成功三段链与资格不合格两用例 | `AftercareProposalFlowTest.java:74-140`、`:143-178` |
| `RefundProposalView` 字段（eligible/amountFen/reason/requiresHumanApproval/nextAction/policyVersion/disclaimer） | `shoppilot-tool-api/src/main/java/com/shoppilot/tool/view/RefundProposalView.java:10-18` |
| `RefundEligibilityView` 字段（不含 tenantId/customerId/手机号/地址） | `shoppilot-tool-api/src/main/java/com/shoppilot/tool/view/RefundEligibilityView.java:11-24` |
| `ToolDispatcher` 可读 label（`正在判断订单 … 的退款资格...`、`正在为订单 … 生成退款提案...`） | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/ToolDispatcher.java:309-310`（b23-impl @ 72b1567） |
| 固定话术「已生成只读退款提案，实际退款仍需人工审核，到账由支付渠道处理。」 | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/aftercare/AftercareProposalService.java:242` |
| 治理门 1：协议层 `AFTERCARE_TOOLS` 仅三只读工具，无写入口 | `shoppilot-tool-api/src/main/java/com/shoppilot/tool/ToolContracts.java:29-30`（契约引用 `:28-30`） |
| 治理门 2：非协议面工具（含写工具）`TOOL_NOT_ALLOWED`，不 dispatch | `AftercareProposalService.java:170-176`（b23-impl 实为 :172-175 附近） |
| 治理门 3：缺 `customerId` 令牌 → 403 `role.denied` | `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/AftercareProposalController.java:35-38` |

## 演示口径差异（如实标注）

- 种子单（`SeedRunner.java`）的 `createdAt` 相对进程 `Instant.now()`；B23-SP 单测 `RefundEligibilityTest` 用 `NOW=2026-12-17T12:00:00Z`，而 `AftercareProposalFlowTest` 的 JSON 夹具用 `evaluatedAt=2026-12-17T00:00:00Z`。演示脚本取后者整组 JSON 形状（90001 created `2026-12-15T00:00:00Z`、deadline `2026-12-22T00:00:00Z`），全量合成、固定值，不随本机时钟漂移；不声称是 DB 实时查询结果。
- 脚本不 import/调用 Java 服务；事件由脚本按节奏驱动（默认步间 0.65s，`--no-pace` 关闭），页面标注「演示节奏，非真实耗时」。
- 演示样本 90003 的 `createdAt` 取 2026-11-27（20 天前），满足 `createdAt + 7d < NOW` → `deadline=2026-12-04`、`WINDOW_EXPIRED`。

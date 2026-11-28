# 票 241：qwen-plus gold 红点裁决（R15，选项 A）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0031（验收触发）、0091（程序范围）
Status: done（2026-11-29 所有者书面签收；独立 Verifier PASS，P0/P1 无；定向 10/10、无代码改动；合并 `bc50847`；`ci-subset` `46184196985` success）　Claimed by: Codex　Blocked by: 238（已合并 `8485fc2`）
契约：[plans/241-r15-gold-redpoint-adjudication.md](../../plans/241-r15-gold-redpoint-adjudication.md)（2026-11-29 冻结）

## What to build

按所有者 2026-11-29 的 **A** 裁决执行：扩 T0 显式升级词表 + 补 UNKNOWN
「不调工具」护栏。R15 基线之后票 163/164/165 已实现同类修复，本票先在
dev 档逐条复核 10 个原句，只有仍缺口时才做最小补丁。

1. ESC-03 / 05 / 14 / 18 → `ESCALATE`、零工具、`USER_REQUESTED` 工单；
2. UNK-06 / 12 / 16 → `UNKNOWN`、零工具；
3. ACT-LOG-06 / 09 → `ACTION_LOGISTICS` + `queryLogistics`；
4. ACT-ORD-13 → 按票 165 为 `ACTION_ADDRESS` + 结构化槽位；
5. 全量 180 复跑受预算限制，登记为后续项；不改 gold/阈值/分母/`judge()`。

## 边界

- 不加裸「真人/活人」，保留否定与描述保护。
- 不为 UNKNOWN 三句全局关闭工具面。
- 不用定向 10 条冒充全量 180；未跑就照登。

## Verify

见契约 AC1–AC6。

## Handoff notes

**开票时事实（2026-11-29）**

- R15 基线 `eval/results/tool-eval-20261020-125346-dev-gold-qwenplus-r7r14.csv`
  的 10 条缺口与选项 A 同源。
- 票 163（2026-10-27）已加入口语升级短语与否定保护；票 164 已让
  UNKNOWN 三句不调工具并补物流改绑；票 165 已把 ACT-ORD-13 改为地址
  多意图 + 结构化槽位。三者均 implemented，但都没有重跑 180 gold。
- 本票先复核现状，避免重复实现；全量 gold 换代另登记。

**定向复核（2026-11-29，dev 档 qwen-plus，HEAD 分支工作树）**

- 首轮 8 项失败是环境：`shoppilot-postgres` 容器未起（15432 无监听），
  工具调用与落工单均抛 `null`。起库并重启 biz-mock/ticket/gateway 后复跑，
  同一脚本 **10/10 PASS**；首轮不计入代码结论。
- 第二轮逐条读数：
  - ESC-03 / 05 / 14 / 18：`intent=ESCALATE`、`toolUsed=false`、
    `fallback=USER_REQUESTED`、均拿到工单号（如 `T1795895487697-0`）；
  - UNK-06 / 12 / 16：`intent=UNKNOWN`、`toolUsed=false`、`plan=[]`、
    `slotAsked=false`；
  - ACT-LOG-06 / 09：`intent=ACTION_LOGISTICS`、实际工具 `queryLogistics`，
    未落到 `queryOrderDetail`；
  - ACT-ORD-13：`intent=ACTION_ADDRESS`、`slotAsked=true`、无写工具调用。
- 结论：选项 A 的四类修复已由票 163/164/165 落地，本票**不改代码**；
  契约的 AC5 条件分支未触发。
- 原始输出（本机，不入库）：
  `logs/round64-241-r15-targeted-run2.out`；首轮环境失败留在
  `logs/round64-241-r15-targeted.out` 作为排除依据。

**未达成 / 边界**

- 只跑 10 条定向，未重跑全量 180；R15 的 4 个意图比率仍是 2026-10-20
  基线，不能把 10/10 写成「180 已转绿」。
- 全量 180 复跑与 gold 基线换代需另开票/等预算重置；不改 gold、阈值、
  分母、`judge()`。
- 本机为跑 dev 档临时关闭 Feishu 连接（本地 runner 环境，不改仓库配置），
  并用 `docker compose --profile full up -d postgres` 恢复数据库。

**独立 Verifier 裁决（2026-11-29，HEAD `e19fd29`）**

- 结论：**PASS**；P0 无、P1 无。Verifier 独立首跑即 **10/10 PASS**
  （dev / qwen-plus / circuit CLOSED），未采信实现方对首轮环境失败的叙述。
- AC1–AC6 全部 PASS；ESC 四张工单回查 8092 均 HTTP 200
  （`OPEN / DEGRADE / USER_REQUESTED / T001`）；ACT-LOG-09 trace 有
  `tool-bound queryLogistics from queryOrderDetail`；
  ACT-ORD-13 trace 有 `tool-bound modifyDeliveryAddress from queryOrderDetail`
  但无写工具执行。
- 本票提交 `e19fd29` 仅 7 个文件，全部在 Allowed paths；无 Java、测试、
  eval/gold 改动；未弱化断言，未把定向 10 条写成全量 180。
- 残余边界：**R15 按「缺陷已闭合」关闭，不等于全量 180 比率已达标**；
  比率仍按 2026-10-20 基线读，全量复跑与 gold 换代另开票。

**签收与合并（2026-11-29）**

- 所有者书面签收，明确接受「R15 按缺陷闭合、全量 180 未复跑」的口径；
  以 `--no-ff` 合并为 `bc50847`
  （`merge: round64 R15 定向复核（票 241，所有者签收）`）。
- 分支提交：`e19fd29`（开票 + 10/10 证据）、`c86ce28`（Verifier 裁决）。
- 本票无代码改动；合并内容为契约、票面、定向脚本、tracker、spec、EVIDENCE
  与 `registered-debt` 的 R15 归档。
- 合并与收口推送后 `ci-subset` run `46184196985` **success**
  （HEAD `1cdb84d`）。

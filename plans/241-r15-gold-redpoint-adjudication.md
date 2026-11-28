# 票 241 契约：qwen-plus gold 红点裁决（R15，选项 A）

- Round: 64
- 类型: 产品行为裁决执行 + 定向复核（R15；ADR 0031 / 0091）
- 开票依据: 所有者 2026-11-29 在 A/B/C 中选择 **A**：
  「扩 T0 显式升级词表 + 补 UNKNOWN 的『不调工具』护栏」
- 证据: `eval/results/tool-eval-20261020-125346-dev-gold-qwenplus-r7r14.csv`
  （R15 基线，2026-10-20）。基线之后，票 163（显式升级）、164
  （动作工具准入与物流意图边界）、165（多意图优先级）已于 2026-10-27
  实现同类修复，且已有 JVM 用例
- Implementer: 独立分支 `codex/241-r15-gold-redpoint`
- Verifier: 独立 subagent；命令由 Verifier 亲跑
- Blocked by: 238（已合并 `8485fc2`）

## 问题

R15 基线（2026-10-20，qwen-plus 180 条）有 10 条与选项 A 同源的缺口：

| 分区 | 用例 | 基线表现 |
| --- | --- | --- |
| ESCALATE | ESC-03 / 05 / 14 / 18 | 「真人给我 / 拍板的客服 / 机器人办不了就叫人 / 没个活人」未进 T0 升级词表，被动作或政策意图抢走 |
| UNKNOWN | UNK-06 / 12 / 16 | 「笑话 / 便宜点 / 写诗」被模型选 `queryOrderDetail` 追问单号 |
| ACTION_LOGISTICS | ACT-LOG-06 / 09 | 「有没有人代收 / 这单发了没」选了 `queryOrderDetail` 而非 `queryLogistics` |
| ACTION_ORDER | ACT-ORD-13 | 「改地址 + 现在什么状态」被订单查询抢走；票 165 已把它改为地址多意图 + 结构化槽位 |

基线与当前代码之间隔了票 163/164/165（2026-10-27，均为 implemented）：
口语升级短语、否定保护、UNKNOWN 不调工具、物流改绑、地址多意图都已有
代码与 JVM 用例。因此本票**先验证现有实现是否已闭合这 10 条**；只有活体
仍缺口时才做最小补丁，不重复造轮子。

## 目标

1. 在 dev 档（qwen-plus）逐条发这 10 个原句，记录 `intent`、`toolUsed`、
   `plan`、`fallbackReason`、`slotAsked`、`ticketId`；
2. 按所有者选项 A 的产品语义判定：
   - 4 条 ESCALATE：`intent=ESCALATE`、无工具调用、`USER_REQUESTED` 出口；
   - 3 条 UNKNOWN：`intent=UNKNOWN`、`toolUsed=false`、`plan=[]`；
   - 2 条物流：`intent=ACTION_LOGISTICS` 且实际工具为 `queryLogistics`；
   - ACT-ORD-13：按票 165 的产品裁决，`intent=ACTION_ADDRESS`、
     `slotAsked=true`、不调用写工具；
3. 任一条仍缺口 → 只在 `triage`/`agent` 允许路径内做最小修复并补用例；
4. 全量 180 复跑受预算限制（今日剩余约 23 万 token），本票只跑 10 条定向；
   全量复跑与 gold 基线换代登记为后续项，不改 gold/阈值/分母/`judge()`。

## Allowed paths

- `plans/241-r15-gold-redpoint-adjudication.md`
- `.scratch/shoppilot-mvp/issues/241-r15-gold-redpoint-adjudication.md`
- `.scratch/shoppilot-mvp/round64-spec-residual-hardening.md`
- `.scratch/shoppilot-mvp/README.md`
- `.scratch/shoppilot-mvp/registered-debt.md`
- `scripts/verify-r15-targeted.ps1`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/triage/T0RuleLayer.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/ToolDispatcher.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/triage/T0RuleLayerTest.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/web/GatewayMainPathJvmTest.java`
- `docs/EVIDENCE.md`
- `docs/STATUS.md`（生成）

若根因落在上述路径之外，先修订本契约的 Allowed paths，再动那些文件。

## Acceptance criteria

- **AC1（ESC 四句）**：ESC-03 / 05 / 14 / 18 在 dev 档均
  `intent=ESCALATE`、`toolUsed=false`、`fallbackReason=USER_REQUESTED`，
  且拿到 `ticketId`；不得进入工具/模型定案。
- **AC2（UNKNOWN 三句）**：UNK-06 / 12 / 16 均 `intent=UNKNOWN`、
  `toolUsed=false`、`plan=[]`，答案不得追问订单号。
- **AC3（物流两句）**：ACT-LOG-06 / 09 均 `intent=ACTION_LOGISTICS`，
  实际工具为 `queryLogistics`；若模型误选 `queryOrderDetail`，dispatch
  改绑必须生效并在 trace 留痕。
- **AC4（地址多意图）**：ACT-ORD-13 按票 165 裁决为
  `intent=ACTION_ADDRESS`、`slotAsked=true`、无写工具调用；gold 的
  `ACTION_ORDER` 期望视为已被产品裁决取代，不改 gold。
- **AC5（最小修复）**：仅当 AC1–AC4 有实测缺口时改代码；修复须补/改
  JVM 用例证明目标形态，不得弱化既有断言、不得新增裸词误伤否定句。
- **AC6（回归与文档）**：代码改动跑窄测 + `.\mvnw.cmd -B -ntp verify`；
  新脚本跑 `check-ps-syntax.ps1`；文档三门禁全过；`git diff --check` 与
  `git status --short` 干净。

## Forbidden

- 不改 gold、评测分母、阈值、`judge()`、Handoff golden。
- 不把裸「真人 / 活人」加进词表；必须保留票 163 的否定/描述保护。
- 不为让 UNKNOWN 三句过而全局关闭工具面。
- 不用单次定向通过冒充全量 180 复跑；全量未跑必须照登。
- 不改限流、情绪门、缓存或 FallbackReason 枚举。

## Verification commands

```powershell
# 定向 10 条（dev 档 qwen-plus；栈已起）
pwsh -NoProfile -File scripts/verify-r15-targeted.ps1

# 脚本改动后
pwsh -NoProfile -File scripts/check-ps-syntax.ps1

# 代码改动后
.\mvnw.cmd -B -ntp verify

# 文档改动后
python scripts/verify_doc_truth.py
python scripts/gen_status.py --check
python scripts/check_doc_links.py

git diff --check
git status --short
```

# 票 238：极性守卫前置稳定性（U11）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0006（写回资格）、0018（L1-only 写回）、0031（验收触发）、0091（程序范围）
Status: done（2026-11-29 所有者书面签收；独立 Verifier PASS-with-registered-unmet，P0/P1 无；合并 `8485fc2`；`ci-subset` `46179361615` success）　Claimed by: Codex　Blocked by: 240（已合并 `2ec283a`）
契约：[plans/238-u11-polarity-precondition-stability.md](../../plans/238-u11-polarity-precondition-stability.md)（2026-11-29 冻结）

## What to build

1. 在同一 warm local 窗口连续跑 `scripts/verify-polarity.ps1` 3 次，
   记录每次退出码与 L2 前置、守卫增量、探针 A/B 读数；
2. 3/3 通过则把 U11 的「前置不稳定」改成有证据的间歇结论，判据与门禁保持；
3. 任一 exit 3 则用 `shoppilot_cache_writeback_l1_only_total` 与
   `shoppilot_writeback_dropped_total` 区分 L1-only 与降级资格拒绝；
   只有稳定复现且根因在缓存层时才做最小修复并补 JVM 用例。

## 边界

- 不改探针问法、断言语义、退出码、0.95 阈值、gold/分母/`judge()`。
- 不摘极性守卫，不跳过 L2 前置，不把 exit 3 当 PASS。
- 不以单次通过证明稳定，不靠重启服务制造 warm。

## Verify

见契约 AC1–AC6。

## Handoff notes

**开票时事实（2026-11-29）**

- 2026-10-19 矩阵两次停在极性步前置：一次「L2 里没有源条目」，一次
  「探针 A `cache=NONE`」；守卫计数器 +0 是因为根本没命中 L2。
- 2026-11-25 warm 状态全量矩阵一次通过
  （`logs/acceptance-run-20261125-041533.log`），按间歇保留。
- 本机 `OLLAMA_MAX_LOADED_MODELS=1`；`bge-m3` 与 `qwen2.5:3b` 会换入换出，
  是「向量不可用」的已知环境来源。
- 本票先取样再决定是否改代码；无复现证据不动缓存层。

**取样结果（2026-11-29，HEAD `008d75a` + 仅票面/契约未提交改动）**

- 环境：local 档网关 `8082`、biz-mock `8091`、ticket `8092`、Qdrant
  `16333`、ES `19200`、Ollama `11434` 全程未重启；
  `/ops/circuit` 读数 `llmMode=local`、`llmModel=qwen2.5:3b`。
- 预热：先发一次「这个能退吗」(`intent=POLICY_RETURN`、`cache=NONE`，
  6.6s)，再连续取样 3 次。
- 3 次取样全部 **exit 0**，逐次读数一致：
  - 源问法第二次 `cache=L1`；L2 前置探针「这个能退么」第 1 次即
    `cache=L2`；
  - 探针 A「这个不能退吗」`intent=POLICY_RETURN`、`cache=NONE`，
    `shoppilot_cache_l2_polarity_blocked_total` 增量 **+1**，答案不复读；
  - 探针 B「这个是不是不能退」`cache=L2`、守卫增量 **0**，答案不等于源答案
    （复用同极性子条目）。
- 原始日志（本机，不入库）：
  `logs/round64-238-polarity-warm-1-20261129-025048.out`、
  `logs/round64-238-polarity-warm-2-20261129-025106.out`、
  `logs/round64-238-polarity-warm-3-20261129-025115.out`。
- 采样结束后 `ollama ps` 显示 `qwen2.5:3b` 常驻、`bge-m3` 已被换出，
  证明 `OLLAMA_MAX_LOADED_MODELS=1` 的换入换出仍在；本轮在该状态下
  3/3 通过，前置未被打穿。
- 按 AC3 结论：**不改代码**；判据、门禁、0.95 阈值、探针问法零改动。

**三个现场追问**

1. **3/3 通过能否关掉 U11**：不能宣称永久修复。通过只证明同一 warm 窗口
   下前置稳定；`MAX_LOADED_MODELS=1` 的换入换出仍是环境风险。登记保留，
   只在再次出现 exit 3 时按 AC4 取证（先读 `writeback_l1_only` 与
   `writeback_dropped`），不把 exit 3 当防线失效。
2. **为什么不做「多加载一个模型」的环境修复**：那是本机 Ollama 配置，
   不是产品代码；本票目标是判定门禁是否可信。3/3 已足以说明守卫与前置
   在当前 warm 窗口可用，改环境会掩盖真实部署约束。
3. **L2 前置首次即命中的意义**：2026-10-19 的失败不是「每次必现」；
   本轮写入资格、向量化与 L2 过滤均正常。若未来复现，优先查那一刻的
   `shoppilot_cache_writeback_l1_only_total` 是否增长，再决定是向量服务
   还是降级资格。

**未达成 / 边界**

- 不覆盖冷启动窗口（首次请求加载 3B/bge-m3 的延迟）；本票只覆盖 warm。
- 不证明其它机器或 `MAX_LOADED_MODELS>1` 的行为。
- 不新增缓存层代码或用例；AC5 的条件分支未触发。

**独立 Verifier 裁决（2026-11-29，HEAD `81bdbb2`）**

- 结论：**PASS-with-registered-unmet**；P0 无、P1 无（首轮唯一 P1 为
  `docs/EVIDENCE.md` 日志通配符覆盖不全，已在 `81bdbb2` 修为三个完整路径
  并复核关闭）。
- Verifier 亲跑同一 warm 窗口 3 次，全部 exit 0；逐次读数：
  源问法第二次 `L1`、L2 前置第 1 次 `L2`、探针 A `POLICY_RETURN`/`NONE`
  守卫 +1（3→4→5→6）、探针 B `L2` 且答案≠源、`l1only/dropped` 全程 0/0。
- AC1–AC3、AC6 PASS；AC4/AC5 因无 exit 3 为 N/A，条件修复分支未触发。
- `git diff main..HEAD --name-only` 仅 6 个文档/tracker 文件，全部在
  Allowed paths；无 Java、脚本、配置或 `STATUS.md` 改动；
  `scripts/verify-polarity.ps1` 相对 `main` 零 diff。
- 文档三门禁、`check-ps-syntax.ps1`、`git diff --check` 全过；
  `git status --short` 空。
- 未合并、未推送、未重置预算；分支
  `codex/238-u11-polarity-precondition`。

**签收与合并（2026-11-29）**

- 所有者书面签收；以 `--no-ff` 合并为 `8485fc2`
  （`merge: round64 极性守卫前置取样（票 238，所有者签收）`）。
- 分支提交：`c4005aa`（开票 + 3/3 取样证据）、`81bdbb2`（修正证据指针）、
  `3ce0731`（Verifier 裁决记录）。
- 本票无代码改动；合并内容仅契约、票面、tracker、spec 与 EVIDENCE。
- 合并与收口推送后 `ci-subset` run `46179361615` **success**
  （HEAD `4897a73`）。

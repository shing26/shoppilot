# 票 238 契约：极性守卫前置稳定性（U11）

- Round: 64
- 类型: 稳定性取样 + 条件修复（U11；ADR 0006 / 0018 / 0031 / 0091）
- 开票依据: 所有者 2026-11-29 签收票 240 后，按 round64 第二波顺序
  **240 → 238 → 241 → 237 → 239** 领取
- 证据: 2026-10-19 全量矩阵两次停在极性步前置（一次「L2 里没有源条目」，
  一次「探针 A `cache=NONE`」）；2026-11-25 warm 状态一次通过
  （`logs/acceptance-run-20261125-041533.log`）。登记为间歇，未证明是
  round33/34 的 L2 分区或平台桶改动导致
- Implementer: 独立分支 `codex/238-u11-polarity-precondition`
- Verifier: 独立 subagent；命令由 Verifier 亲跑
- Blocked by: 240（已合并 `2ec283a`）

## 问题

`scripts/verify-polarity.ps1` 的安全断言建立在「L2 里确实有一条源问法向量」
这个前置上。前置不成立时脚本以 exit 3 单独收场，不把环境问题误报成防线失效。

2026-10-19 的两次矩阵都在这个前置上失败：`shoppilot_cache_l2_polarity_blocked_total`
增量为 0 不是因为守卫没拦，而是因为请求根本没有命中 L2。候选成因有两条：

1. 向量化失败时写回只落 L1（ADR 0018 拆掉向量门后的允许形态）；
2. 稠密召回同时失败时整条写回被「检索未降级」资格拒掉（ADR 0006）。

本机 `OLLAMA_MAX_LOADED_MODELS=1`，`bge-m3` 与 `qwen2.5:3b` 在
生成/嵌入之间换入换出；2026-11-25 同机 warm 状态一次通过，说明不是恒定失败。

## 目标

先取样，再决定是否修：

1. 在同一 warm 窗口（网关、biz-mock、Qdrant、ES、Ollama 不重启）连续跑
   `verify-polarity.ps1` **3 次**，每次记录退出码与关键读数；
2. 3/3 通过 → 以证据关闭/降级 U11 的「前置不稳定」叙述，判据与门禁不动；
3. 任一次 exit 3 → 用现有指标与日志区分「L1-only」与「降级资格拒绝」，
   只有能稳定复现且根因落在缓存层时才做最小修复，并补 JVM 用例。

## Allowed paths

- `plans/238-u11-polarity-precondition-stability.md`
- `.scratch/shoppilot-mvp/issues/238-u11-polarity-precondition-stability.md`
- `.scratch/shoppilot-mvp/round64-spec-residual-hardening.md`
- `.scratch/shoppilot-mvp/README.md`
- `.scratch/shoppilot-mvp/registered-debt.md`
- `scripts/verify-polarity.ps1`（仅加读数/诊断输出，不改探针语义与断言强度）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/cache/**`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/cache/**`
- `docs/EVIDENCE.md`
- `docs/STATUS.md`（生成）

若根因落在上述路径之外（例如 `knowledge/**` 或检索客户端），必须先修订本
契约的 Allowed paths，再动那些文件。

## Acceptance criteria

- **AC1（同一 warm 窗口）**：local 档网关、biz-mock、Qdrant、ES、Ollama
  在 3 次取样期间不重启；每次取样前只做一次源问法预热，不重建缓存服务。
  记录 `/ops/circuit` 的 `llmMode=local` 与模型名。
- **AC2（三次取样可复核）**：每次记录退出码、源问法第二次 `cacheLayer`、
  L2 前置探针 `cacheLayer`、探针 A 的 `intent/cacheLayer` 与
  `shoppilot_cache_l2_polarity_blocked_total` 增量、探针 B 的
  `cacheLayer/answer` 对比；原始输出入 `logs/`（本机），摘要入
  `docs/EVIDENCE.md`。
- **AC3（3/3 通过路径）**：若三次全部 exit 0，把 U11 从「前置不稳定」改为
  「warm 窗口 3/3 通过、判据与门禁保持」；不删登记、不改任何断言。
- **AC4（复现失败路径）**：任一次 exit 3 时，必须读到并记录
  `shoppilot_cache_writeback_l1_only_total`、`shoppilot_writeback_dropped_total`
  与检索降级指标，区分「L1-only 写回」与「整条被降级资格拒绝」；没有这两个
  读数不得把失败归因成向量不可用。
- **AC5（条件修复）**：只有在同一 warm 窗口稳定复现同类失败时才改缓存层；
  修复须有 JVM 用例证明「失败形态 → 目标形态」，既有断言不得弱化，极性门禁
  不得摘除。不得为了让前置成立而降低 0.95 阈值或改探针问法。
- **AC6（回归）**：代码改动跑窄测 + `.\mvnw.cmd -B -ntp verify`；
  脚本改动跑 `pwsh -NoProfile -File scripts/check-ps-syntax.ps1`；
  文档改动跑 `verify_doc_truth.py` / `gen_status.py --check` /
  `check_doc_links.py`；最后 `git diff --check` 与 `git status --short`。

## Forbidden

- 不改 `scripts/verify-polarity.ps1` 的探针问法、断言语义、退出码含义。
- 不把 exit 3 当 PASS；不跳过 L2 前置；不摘极性守卫；不降 0.95 阈值。
- 不改 gold、评测分母、`judge()`、限流/检索降级阈值。
- 不重启缓存/向量服务来制造「warm」；不以单次通过证明稳定性。
- 不在无复现证据时改缓存写回或检索降级逻辑。

## Verification commands

```powershell
# 取样（local 档；栈已起）
pwsh -NoProfile -File scripts/verify-polarity.ps1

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

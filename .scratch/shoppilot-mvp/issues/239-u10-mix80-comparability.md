# 票 239：mix80 压测工装可比性（U10）

Round: 64（内部试用就绪第二波；ADR 0091）
ADR: 0003（缓存准入）、0007（意图判定）、0068（跨店共享）、0084（命中判据）、0091（程序范围）
Status: done（2026-11-29 所有者书面签收；独立 Verifier PASS，P0/P1 无；合并 `7c6849e`；`ci-subset` `46247429976` success）　Claimed by: Codex　Blocked by: 237（已合并）
契约：[plans/239-u10-mix80-comparability.md](../../plans/239-u10-mix80-comparability.md)（2026-11-29 冻结）

## What to build

1. Locust 每次请求生成唯一 `X-Conversation-Id` 与 `idempotencyToken`
   （运行级 ID + 进程 ID + 单调序号 / UUID），不再用
   `perf-{customer}-{int(started)}`；`AsyncLoadGen.java` 同步修掉
   worker 间 `async-{tenant}-{seq}` 碰撞。
2. 对 `HOT_EXACT` 8 条热点做当前 HEAD 活体探针；修复唯一不可缓存的
   `退款多久到账`：T0 增一条窄的退款时限规则，判 `POLICY_RETURN`，
   同时保持 `退款到账了吗` / `退款审核要几天` 不被吸进政策。
3. 用 `perf`（MockLLM + 真实 bge-m3）复跑 mix80 100/200/400 三档，
   与 09-08 final、10-18 onepost 同口径并排登记。

## 边界

- 不删热点文本、不改分母 / `admitted` 公式 / gold / 阈值 / `judge()`。
- 不用 dev / qwen-plus 跑压测。
- 不修改 09-08 / 10-18 历史产物。

## Verify

见契约 AC1–AC8。

## Handoff notes

**开票时事实（2026-11-29，HEAD `420288d`）**

- `locustfile.py` 用 `perf-{customer}-{int(started)}` 做会话号，
  同一买家同秒并发共用一个会话；`AsyncLoadGen.java` 用
  `async-{tenant}-{seq}`，多 worker 的 `seq` 都从 0 开始。
- **AC6 三档对照（requests / admitted / l1 / total）**：09-08 final 100 并发
  `21,345 / 16,682 / 16,682 / 0.7815`；10-18 onepost 100 并发
  `39,680 / 20,487 / 20,453 / 0.5159`；本轮 100 并发
  `33,636 / 29,550 / 29,451 / 0.8773`。10-18 的差额在准入前，
  不在准入内命中率。
- 当前 HEAD 活体探针（T001、perf、唯一会话、每条两次）：
  8 条热点中 7 条第二次 `cacheLayer=L1`；`退款多久到账` 两次都是
  `intent=UNKNOWN / triageLayer=NONE / cacheLayer=NONE`。
- gold `eval/adversarial-pairs.json` 与 `eval/tool-cases.jsonl`
  的 `P-RET-05` 都把退款时限问法标为 `POLICY_RETURN`；
  `退款审核要几天` 在 adversarial-pairs 中标为 `ACTION_REFUND`。
- 本机 Ollama bge-m3 因显存/内存压力无法装载；查询侧车
  `127.0.0.1:8110/api/embed` 可用，网关以
  `SHOPPILOT_EMBEDDING_SIDECAR_URL` 走运行期查询向量化，
  预热/质心仍走 Ollama。该环境边界需在证据里写清。

**实现（2026-11-29，分支 `codex/239-u10-mix80-comparability`）**

- `loadtest/request_ids.py`：运行级随机 ID + 进程 ID + 单调序号；
  `conversation()` 逐请求唯一，`idempotency()` 用独立 UUID。
  `loadtest/locustfile.py` 改用 `MINTER`，不再用
  `perf-{customer}-{int(started)}`。
- `loadtest/AsyncLoadGen.java`：加运行级 `RUN_ID`，会话号与幂等键
  都带它，并把 worker 序号写进会话号/幂等键；worker 间不再从同一个
  `async-{tenant}-{seq}` 起步。
- `T0RuleLayer.java`：新增 `REFUND_TIMELINE` 窄正则——只认
  「退款/退钱/返款/退回的钱/钱 + 时间词 + 到账/退回/返还/退到」；
  `policyIntent` 与 `looksPolicyShaped` 同源使用。`退款到账了吗`
  （无时间词）与 `退款审核要几天`（时间词后无到账语义）保持 T0 不定案。
- `T0RuleLayerTest.java`：政策表新增 2 条正例，新增 2 条负例；
  窄测 **68/68**。
- 全仓 `.\mvnw.cmd -B -ntp verify`：**BUILD SUCCESS**，
  **907 tests / 149 suites**，0 failures / 0 errors / 0 skipped。
- `loadtest/test_request_ids.py`：6/6，20,000 次会话号与幂等键均无重复，
  两个运行/进程命名空间不重叠，并静态钉住 locustfile / AsyncLoadGen
  不再回退旧写法。
- 活体热点探针（`perf`、T001、唯一会话、每条两次）：
  修复前 7/8 第二次 `L1`，`退款多久到账` 为 `UNKNOWN/NONE/NONE`；
  T0 修复后 8/8 第二次 `L1`，`退款多久到账` 首跳
  `POLICY_RETURN/T0`、第二跳 `L1`。`退款到账了吗` 仍
  `ACTION_REFUND/SLOT` + `slotAsked=true`。
- mix80 复跑（`perf` / `MockLLM` / `mock://none`；前后
  `tokensUsedToday=460,784` 不变）：
  100 并发 `requests=33,636 / admitted=29,550 / total=0.8773 /
  admitted_hit=0.9986`；
  200 并发 `44,905 / 39,449 / 0.8785 / 1.0`；
  400 并发 `57,067 / 50,168 / 0.8791 / 1.0`；
  三档 `failure=0`、`rate_limited=0`。
- AC6 并排对照（requests / admitted / l1 / total）：09-08 final 100 并发
  **21,345 / 16,682 / 16,682 / 0.7815**；10-18 onepost 100 并发
  **39,680 / 20,487 / 20,453 / 0.5159**；本轮 100 并发
  **33,636 / 29,550 / 29,451 / 0.8773**。
- 产物：`loadtest/results/ladder-mix80-perf-20261129-134944-u10.csv`、
  `env-mix80-perf-20261129-134944-u10.json`。

**边界**

- `退款审核要几天` 的 gold 是 `ACTION_REFUND`，当前 HEAD 活体仍是
  `UNKNOWN/NONE`；本票只保证 T0 不把它吸成政策，意图级差距未修。
- 本机 Ollama bge-m3 因内存压力无法装载；本轮运行期查询向量化走
  `127.0.0.1:8110` 侧车，预热/质心仍走 Ollama。该边界不改变
  `perf` / MockLLM 的生成侧口径。

**独立 Verifier 首轮（2026-11-29，HEAD `ea84295`）：FAIL，P0 无，P1 两项**

- **P1-1 已整改**：`AsyncLoadGen.java` 的 `seq` 是每个 worker 线程内从 0
  开始，800 并发/3 账号下约 267 个线程会生成相同会话号。修复：lambda
  外捕获 `workerIndex`，会话号与幂等键都带
  `RUN_ID + workerIndex + account + seq`；`test_request_ids.py` 增加
  两条静态断言，防止再退回。JDK 21 source-mode 冒烟通过
  （4 并发 / 2 s / 40 成功 / 0 失败）。
- **P1-2 已整改**：AC6 要求的三档四项并排原先只写了 10-18 的
  `admitted/valid` 与本轮三项。已在票面与 `docs/EVIDENCE.md`
  补成 **requests / admitted / l1 / interception_total**：
  09-08 final `21,345 / 16,682 / 16,682 / 0.7815`；
  10-18 onepost `39,680 / 20,487 / 20,453 / 0.5159`；
  本轮 100 并发 `33,636 / 29,550 / 29,451 / 0.8773`。

**独立 Verifier 复验（2026-11-29，HEAD `0eb9d29`）：PASS，P0/P1 清零**

- P1-1 关闭：`AsyncLoadGen.java:114` 捕获 `workerIndex`，会话号/幂等键
  均含 `RUN_ID + workerIndex + tenant + seq`。Verifier 用仓库外临时 HTTP
  桩抓取实际请求头：`--concurrency 6`（3 账号）2 s，**2,592 请求 /
  2,592 会话号 / 2,592 幂等键 / 0 重复组**；真实网关冒烟
  `ok=94, failed=0`；`unittest` 6/6。
- P1-2 关闭：`docs/EVIDENCE.md` 独立 AC6 行与票面 Handoff 均含三档四项，
  逐值与源 CSV 一致。
- 全仓 `mvnw verify` 由 Verifier 重跑：**907 tests / 149 suites**，
  0 failures / 0 errors / 0 skipped，`T0RuleLayerTest` 68/68。
- 文档门禁、PS 语法、`git diff` 全 exit 0；活体
  `perf/MockLLM/mock://none`、`tokensUsedToday=460,784` 不变，
  HOT_EXACT 8/8 第二次 L1。
- AC5 未由复验轮重跑 3×60 s；依据是发压器/网关/产物逐字节同源，
  首轮 Verifier 复跑三档 `0.8789 / 0.8812 / 0.8793`、
  `failure=0`、`rate_limited=0`。

**签收与合并（2026-11-29）**

- 所有者书面签收「签收 239」。
- 以 `--no-ff` 合并为 `7c6849e`
  （`merge: round64 mix80 压测工装可比性（票 239，所有者签收）`）。
- 合并与推送后 `ci-subset` run `46247429976` **success**
  （HEAD `7c6849e`；Handoff golden set 25s、Build and JVM tests 2m53s）。
- 分支 `codex/239-u10-mix80-comparability` 已合并；根 `README.md` 的外部
  展示行/CRLF 改动仍未入库。

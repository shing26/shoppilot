# 票 239 契约：mix80 压测工装可比性（U10）

- Round: 64
- 类型: 压测工装修复 + 判定边界修复（U10；ADR 0003 / 0007 / 0068 / 0084 / 0091）
- 开票依据: 所有者 2026-11-29「推进239」；round64 第二波最后一票
- 证据: `loadtest/results/ladder-mix80-perf-20261018-022109-onepost.csv`
  的 `admitted_delta=20,487 / valid_requests_delta=39,680`（51.6%），
  同期 hot 命中 20,444，说明差额不在缓存命中率，而在约 48% 请求没有
  进入缓存准入；`registered-debt.md` 的 U10 行把原因登记为会话号秒级碰撞
  与 T1 质心误判
- Implementer: 独立分支 `codex/239-u10-mix80-comparability`
- Verifier: 独立 subagent；命令由 Verifier 亲跑
- Blocked by: 237（已合并 `5b64d37`）

## 问题

10-18 的 mix80 绝对拦截率约 52%，不能与 09-08 的 78.2% 直接比较。
当前 HEAD 的活体探针把两笔账分开了：

1. **工装**：`loadtest/locustfile.py` 用
   `perf-{customer}-{int(time.perf_counter())}` 做会话号。同一买家在同一秒
   的并发请求共用一个会话，动作流量堆进同一会话，产生
   `SLOT_UNRESOLVED`；`idempotencyToken` 用毫秒时间戳 + 100 万随机数，
   同毫秒并发仍有碰撞可能。`AsyncLoadGen.java` 的
   `async-{tenant}-{seq}` 在多个 worker 间从 0 重新计数，碰撞更严重。
2. **判定**：10-18 登记的「三条文本被 T1 误判」在当前 HEAD 已只剩一条
   ——`退款多久到账` 被判 `UNKNOWN`，既不是政策也不是动作，因此不进缓存。
   gold 的 `adversarial-pairs.json` 与 `P-RET-05` 都把它标为
   `POLICY_RETURN`；这不是压测池选错，是判定边界漏了一条窄规则。
   `可以指定顺丰吗` 与 `发什么快递` 等其余七条在当前 HEAD 已可缓存。

## 目标

让 mix80 的绝对拦截率重新可比，而不是把数字改绿：

- 每次发压请求都有唯一会话号与唯一幂等键；
- 8 条热点文本全部有 gold 或活体证据证明可进入缓存准入；
- 用当前 HEAD + `perf`（MockLLM + 真实 bge-m3 查询侧车）复跑
  100/200/400 三档，给出与 09-08 同口径的读数；
- 不改判据、不改分母、不改 gold、不删历史产物。

## Allowed paths

- `plans/239-u10-mix80-comparability.md`
- `.scratch/shoppilot-mvp/issues/239-u10-mix80-comparability.md`（新增）
- `.scratch/shoppilot-mvp/round64-spec-residual-hardening.md`
- `.scratch/shoppilot-mvp/README.md`
- `.scratch/shoppilot-mvp/registered-debt.md`
- `loadtest/locustfile.py`
- `loadtest/request_ids.py`（新增）
- `loadtest/test_request_ids.py`（新增）
- `loadtest/AsyncLoadGen.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/triage/T0RuleLayer.java`
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/triage/T0RuleLayerTest.java`
- `loadtest/results/ladder-mix80-perf-*-u10*.csv`（本轮新产物）
- `loadtest/results/env-mix80-perf-*-u10*.json`（本轮新产物）
- `docs/EVIDENCE.md`
- `docs/STATUS.md`（生成）
- `docs/TUNING_PLAN.md`（仅测试计数换代；契约修订 1 补入）
- `README.md`（仅测试计数换代；提交基于 HEAD 的干净 blob，
  不含外部展示行与整文件 CRLF 改动）

若复跑需要改 `scripts/run_loadtest.py` 或 `AsyncLoadGen.java` 之外的
工装，先修订本契约的 Allowed paths。

## 契约修订 1（2026-11-29）

全仓 verify 后测试数从 **903/149** 换代到 **907/149**（T0 新增 4 个
参数化用例）。`verify_doc_truth.py` 同时要求 `docs/TUNING_PLAN.md` 与
根 `README.md` 的计数一致，因此把 `docs/TUNING_PLAN.md` 补进 Allowlist，
只改测试计数，不改判据与结论。根 README 仍只提交基于 HEAD 的干净
blob，排除外部展示行与整文件 CRLF 改动。

## Acceptance criteria

- **AC1（会话号与幂等键唯一）**：Locust 每次请求的
  `X-Conversation-Id` 与 `idempotencyToken` 都由运行级 ID + 进程 ID +
  单调序号/随机 UUID 组成；同一买家同一秒的并发请求不得复用会话号。
  `AsyncLoadGen.java` 同样带运行级 UUID，worker 间不再从同一个
  `async-{tenant}-{seq}` 起步。`loadtest/test_request_ids.py` 用
  stdlib `unittest` 断言 20,000 次生成无重复、两个不同运行/进程命名空间
  不重叠，并静态断言 `locustfile.py` 不再使用
  `int(started)` 作为会话号。
- **AC2（热点全部可准入）**：`HOT_EXACT` 8 条文本在当前 HEAD 的
  `perf` 网关上逐条发两次（唯一会话），第二次必须 `cacheLayer=L1`；
  8/8 通过。不得通过删除热点文本、改 `HOT_EXACT` 或放宽
  `cacheAdmissible()` 达成。
- **AC3（退款时限窄规则）**：T0 只对「退款/退钱/返款/钱 + 时间词 +
  到账/退回」这类**时限问法**判 `POLICY_RETURN`；`退款到账了吗`
  与 `退款审核要几天` 必须保持 T0 不定案（前者是动作状态，后者 gold 标
  `ACTION_REFUND`）。`T0RuleLayerTest` 增补正例、两条负例与
  `cacheAdmissible=true` 断言；既有断言零弱化。
- **AC4（perf 护栏）**：复跑前 `/api/v1/support/ops/circuit` 必须显示
  `llmMode=perf`、`llmModel=MockLLM`、`llmBaseUrl=mock://none`；
  不得用 `.env` 的 dev 覆盖跑出云端 token 账单。使用本机 embedding
  查询侧车时，必须记录它只是运行期查询向量化，预热/质心仍走
  bge-m3；若侧车不可用，按环境阻塞登记，不改成 dev。
- **AC5（同口径复跑）**：`mix80`、`perf`、`4 workers`、每档 60 s、
  默认三店 `mixed`，复跑 100/200/400 三档。每档必须：
  `failure_count=0`、`rate_limited=0`；
  `admitted_delta / valid_requests_delta >= 0.85`；
  `interception_admitted >= 0.99`；
  `interception_total >= 0.75`。
  三档任一不满足即登记实测值与归因，不改分母或阈值。
- **AC6（历史对照）**：报告必须并排列出 09-08 final、10-18 onepost 与
  本轮 100 并发档的 `requests / admitted / l1 / interception_total`，
  并写清 10-18 的 51.6% 是“准入前流失”，不是“准入内命中下降”。
  09-08 与 10-18 的原始 CSV 不修改、不删除。
- **AC7（回归与文档）**：
  `T0RuleLayerTest` 窄测、`.\mvnw.cmd -B -ntp verify`、
  `pwsh -NoProfile -File scripts/check-ps-syntax.ps1`、
  `python -m unittest loadtest.test_request_ids`（用
  `.venv-loadtest` 或能导入 locust 的解释器）通过；
  `python scripts/gen_status.py` 重生成 `docs/STATUS.md` 且 `--check`
  通过；`verify_doc_truth.py`、`check_doc_links.py`、`git diff --check`
  通过。
- **AC8（流程）**：独立 Verifier 亲跑 AC1–AC7，P0/P1 清零；
  所有者书面签收后才合并。未实跑的步骤不得写成 PASS。

## Forbidden

- 不删、替换或缩短 `HOT_EXACT` 来绕开不可缓存的文本；不改
  `admitted` / `interception` 的分母与公式。
- 不改 gold、T1 质心样本、判定阈值、`judge()`、限流或缓存准入规则；
  不为让 mix80 变绿把 `UNKNOWN` 直接当政策。
- 不用 `dev` / qwen-plus 跑本轮压测；不把 `.env` 的
  `SHOPPILOT_LLM_MODE=dev` 当作 perf 读数。
- 不修改 09-08 / 10-18 的历史 CSV、env JSON 与报告数字。
- 不把「100 并发一档通过」写成三档通过；不把静态核对写成活体探针。

## Verification commands

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test "-Dtest=T0RuleLayerTest" "-Dsurefire.failIfNoSpecifiedTests=false"
.\mvnw.cmd -B -ntp verify
pwsh -NoProfile -File scripts/check-ps-syntax.ps1
D:\ShopPilot\.venv-loadtest\Scripts\python.exe -m unittest loadtest.test_request_ids
python scripts/gen_status.py
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_doc_links.py
git diff HEAD --check -- . ':(exclude)README.md'
git status --short
```

活体：

```powershell
# 先确认 perf 护栏，再逐条热点探针；再用修复后的 Locust 复跑
python scripts/run_loadtest.py --model mix80 --profile perf --steps 100,200,400 --duration 60 --workers 4 --tag u10
```

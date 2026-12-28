# Aftercare-P0 演示证据：90 秒退款审批主场景（item 281）

- 生成时间：`2026-12-28T08:58:49.250Z`（第二次运行写入本目录 `evidence.json`；第一次运行 `2026-12-28T08:58:48.265Z`）
- 结果：**PASS**（两次运行均为 9/9 步骤通过；`ok=true`；实测 `elapsed_seconds` ≤ 90s）
- 演示实测所在 commit（代码提交）：`e238adb217c6e3d5ac885f60c6fa3ce8a7154105`；实测时 `git status --short` 为空（clean）
- 证据绑定与后续提交关系（对齐仓库先例 `83e869b`，AC-KB-1）：
  - `evidence.json` 的 `headSha=e238adb217c6e3d5ac885f60c6fa3ce8a7154105` 是**演示实测时** clean 工作树的代码提交；实测后未改动任何运行时代码。
  - 后续提交 `9dc9564733ad7ba06561d46eeab5b87d1ded9065`（`docs(281): bind Aftercare-P0 demo evidence`）只新增/修改了 `eval/results/aftercare-p0-demo/evidence.json`、`eval/results/aftercare-p0-demo/report.md` 与 `docs/EVIDENCE.md`；之后的本次中文编码修复提交同样只改这三处证据/文档文件。
  - 因此 `git diff e238adb..HEAD --name-only` 只会列出证据/文档路径（`eval/results/aftercare-p0-demo/**`、`docs/EVIDENCE.md`），代码树与 `e238adb` 完全相同（可用 `git diff e238adb..HEAD -- shoppilot-gateway scripts .env.example .github README.md docs/STATUS.md docs/TUNING_PLAN.md plans` 验证为空）。
  - 证据文件无法包含「写入它自身的那个 commit」的 SHA（自引用不可能）；此处按先例 `83e869b` 采用「代码 commit 绑定 + 可读关系说明」，并显式给出后续 docs/evidence commit `9dc9564`。
- 环境：本机（Windows）无 Docker / pwsh / Node；使用已构建的三个 fat jar（biz-mock `127.0.0.1:8091`、ticket `127.0.0.1:8092`、gateway `127.0.0.1:8082`）+ 本机 Redis 5.0.14.1（`127.0.0.1:16379`，需 Redis Streams；本机另一份 3.2 不支持 Streams，未使用）+ Ollama `bge-m3`（`127.0.0.1:11434`）。本机无 Qdrant/ES，网关启动时检索依赖降级，不影响本次退款审批主场景。
- 模式与边界：**demo 模式 / 合成数据 / 未真退款 / 未发邮件 / 未连外部模型（未跑真实模式）**。`SHOPPILOT_LLM_MODE=demo`、`SHOPPILOT_LLM_API_KEY=`（空）、`SHOPPILOT_IM_FEISHU_ENABLED=false`、`SHOPPILOT_OUTBOUND_ALLOWLIST=`（空）。本报告中的 demo 模板输出与本地假 OpenAI endpoint 只用于证明模式/安全边界与分支可达，不是真实模型质量证据；本次未在线调用任何真实模型。

## 运行方式

按顺序执行两条命令（第一次写临时路径，第二次写入仓库证据路径）：

```powershell
python scripts/aftercare_p0_demo.py --mode demo --evidence <TEMP>/p0demo-live/run1.json
python scripts/aftercare_p0_demo.py --mode demo --evidence eval/results/aftercare-p0-demo/evidence.json
```

本机没有 Docker，因此契约里的 `--up --mode demo`（`docker compose --profile full up -d --build --wait`）一键容器路径未在本机实跑；其命令行/预检/证据契约由 `python scripts/verify_aftercare_p0_demo.py -v`（17 个纯 stdlib 测试，含假栈与本地假 OpenAI endpoint）覆盖，CI 的 0-token 步骤也会运行该脚本。栈就绪后 `--mode demo` 场景本身已在本机真实 JVM/H2 栈上跑通（见下）。

## 两次实跑结果

| 运行 | 输出证据 | elapsed_seconds | 预算 | refundId | 结果 |
| --- | --- | ---: | ---: | --- | --- |
| 第 1 次 | 临时目录 `run1.json` | 2.531s | 90s | 1 | 9/9 PASS |
| 第 2 次 | `eval/results/aftercare-p0-demo/evidence.json` | 0.422s | 90s | 2 | 9/9 PASS |

第二次运行在复位 seed 后得到新的 `refundId`（1 → 2），证明 reset + 唯一 idempotency token 下重复运行仍通过。

## 主场景 9 步读数（evidence.json）

| # | 步骤 | 结果 | 关键读数 |
| --- | --- | --- | --- |
| 1 | `reset_demo_seed` | OK | HTTP 200 |
| 2 | `login_buyer` | OK | role=BUYER |
| 3 | `login_agent` | OK | role=AGENT |
| 4 | `switches_readback` | OK | llmMode=demo, llmBaseUrl=mock://none |
| 5 | `buyer_chat_apply_refund` | OK | tool=applyRefund, tool_status=PENDING_APPROVAL |
| 6 | `agent_pending_queue` | OK | orderNo=90001, refundId=2, status=PENDING_REVIEW |
| 7 | `agent_approve_refund` | OK | refundId=2, status=PROCESSING |
| 8 | `audit_refund_approved` | OK | action=REFUND_APPROVED, actor=agent, actorAuthenticated=true |
| 9 | `buyer_order_readback` | OK | orderNo=90001, refundReview=RELEASED, payoutBoundary=PAYMENT_CHANNEL |

## 安全边界读数

- `/actuator/prometheus` 仅出现 `shoppilot_llm_calls_total{kind="complete",mode="demo"} 0.0` 与 `{kind="stream",mode="demo"} 0.0`；无 `mode="dev"`/`mode="local"` 计数，无外部模型调用。
- 网关启动日志：`FeishuLongConnectionClient - 飞书长连接未启用（enabled=false）`。
- 场景只产生 biz-mock H2 的退款状态迁移（`PENDING_REVIEW→PROCESSING`）与审计事件；未调用任何支付/退款渠道、邮件、飞书或 webhook。
- `evidence.json` 约 1.8 KB，字段不含 token/口令/手机号/详细地址，也不含 `sk-replace-me`。

## 实现方自检（不是验收结论；独立 Verifier 由协调者另派）

| 命令 | 结果 |
| --- | --- |
| `.\mvnw.cmd -B -ntp verify` | BUILD SUCCESS；四模块 26 + 184 + 953 + 51 = **1214 tests / 209 suites**，0 failures / 0 errors / 0 skipped |
| `.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test -Dtest=LlmModeGuardTest,FeishuLongConnectionClientJvmTest,ConfigValidationTest -Dsurefire.failIfNoSpecifiedTests=false` | BUILD SUCCESS；56 tests，0 failures / 0 errors / 0 skipped（LlmModeGuard 6 + Feishu 25 + ConfigValidation 25） |
| `python scripts/verify_aftercare_p0_demo.py -v` | 17 tests OK（纯 stdlib，含 CLI 预检、compose 编排、假栈、假 OpenAI endpoint） |
| `python scripts/verify_doc_truth.py` / `python scripts/gen_status.py --check` | 均通过（测试数锚点 1214 / 209 一致） |
| `python scripts/check_coverage.py` | COVERAGE OK（tool-api 55.72% / biz-mock 84.81% / gateway 71.57% / ticket 78.24%；与 `docs/STATUS.md` 一致，容忍带内） |
| `python scripts/verify_aftercare_live_demo.py` | 7 tests OK |
| `python scripts/b32_aftercare_live_demo.py --no-open --port 0 --selfcheck` | 通过 |
| `python scripts/check_doc_links.py` | 通过 |
| `pwsh -NoProfile -File scripts/check-ps-syntax.ps1` | SKIP：本机无 `pwsh`（由 CI 覆盖） |
| 前端 `npm ci / typecheck / build / test` | SKIP：本机无 `node`/`npm`（由 CI 覆盖） |

## 复核修复记录（2026-12-28，针对独立 Verifier FAIL）

- **P1-1（AC10，已修复）**：上一版 `9dc9564` 的 `report.md` 与 `docs/EVIDENCE.md` 新增段在写入时被 PowerShell 管道编码破坏为 ASCII `?`（中文不可读）。本文件与 `docs/EVIDENCE.md` 已改用 UTF-8 原地重写，中文与边界声明可读；可用 `git cat-file -p HEAD:eval/results/aftercare-p0-demo/report.md` 与 `git cat-file -p HEAD:docs/EVIDENCE.md` 自验。
- **P1-2（AC12，已修复）**：文首补齐了可读的「演示实测 commit `e238adb` ↔ 后续 docs/evidence commit `9dc9564` ↔ 本次编码修复提交」关系说明与验证方法，并引用先例 `83e869b`；`evidence.json` 增加 `gitStatusShort`（实测时为空数组）与 `headNote` 两个可读字段（AC10 必需字段保持不变）。
- 本轮只改证据/文档三条路径（`eval/results/aftercare-p0-demo/evidence.json`、`eval/results/aftercare-p0-demo/report.md`、`docs/EVIDENCE.md`），未改任何运行时代码、测试、构建或依赖；因此不需要重跑全量 Maven，已重跑 `verify_doc_truth.py`、`gen_status.py --check`、`check_doc_links.py`、`verify_aftercare_p0_demo.py` 并全部通过。

## 已知限制（照登）

- 本机无 Docker：`--up` 的 compose 一键路径未在本机实跑；本证据是栈已就绪后用 `--mode demo` 跑出的。`--up` 预检/编排逻辑由 `verify_aftercare_p0_demo.py` 覆盖；真实容器冷启动耗时与 `--up` 活体链路未在本机测量。
- 本机无 Qdrant/ES：网关启动时检索依赖降级；本次主场景不依赖检索/知识库命中，结论不外推到检索或 KB 质量。
- 本机无 pwsh/Node：`check-ps-syntax.ps1` 与前端 `npm` 门禁本机 SKIP（记录为 SKIP，不冒充 PASS），由 CI 覆盖。
- 本机为手工 JVM/H2 + 本机 Redis 5 / Ollama 栈，不是容器全栈或生产部署；`SHOPPILOT_LLM_MODE=demo` 为确定性模板，不是真实模型质量证据；本次未跑 `--mode dev` / `--mode local` 的真实模型分支（该分支出 JVM 单测 + 本地假 OpenAI endpoint 证明，不要求真模型在线）。
- 证据在代码提交 `e238adb217c6e3d5ac885f60c6fa3ce8a7154105` 上采集；后续证据/文档 commit 只动 `eval/results/aftercare-p0-demo/**` 与 `docs/EVIDENCE.md`。实现方未合并、未部署，PR 待独立 Verifier 与 Shing 批准。

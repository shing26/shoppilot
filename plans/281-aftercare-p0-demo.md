# 契约冻结 v1.0 — Aftercare-P0 演示闭环（item 281）

- **批准**：Shing 2026-12-28 14:34 HKT 批准处理尾巴（owner's agent handoff，msg_fe4544c5d4d9）。
- **来源**：Aftercare/ShopPilot P0（依 A+B 差距盘点）。
- **冻结**：Coder 2026-12-28（item 281 评论 e4846 等）；实现方将本契约原样写入 `plans/281-aftercare-p0-demo.md`（PR 内契约副本）。
- **基线**：origin/main = `7d1a82f9f21987c34c0d185ad2e1d678911dbd1c`。
- **确认项（§2.7 四条均按建议）**：
  1. 契约文件 `plans/281-aftercare-p0-demo.md`。
  2. `application.yml` 缺省 `mode` 由 `local` 改 `demo`（`up.ps1` 显式 `-Profile local` 不变；开发者仍可主动选 local）。
  3. 90 秒主场景采用聊天退款审批链（`applyRefund` → `PENDING_APPROVAL` → 坐席 APPROVE → `PROCESSING` + 审计 + 读回）；`AftercareProposalService` 只读提案链在 demo 档走不通（G5），不在本批、不扩 `DemoLlmClient`。
  4. 证据目录固定 `eval/results/aftercare-p0-demo/`。

## 1. 目标与四项交付物

1. **默认 Mock 安全的真实模型演示开关**：未设 `SHOPPILOT_LLM_MODE` 时网关有效模式 = `demo`（不构造 OpenAI/Ollama 客户端，无外呼）；`demo`/`perf`/`replay` 永不发外部模型请求；`SHOPPILOT_LLM_MODE=dev` 时启动前校验 `SHOPPILOT_LLM_BASE_URL` 非空且 `SHOPPILOT_LLM_API_KEY` 非空、非占位（`sk-replace-me`/`replace-with-*`），不满足 fail-fast（报错点名变量与 mode，绝不发 HTTP 请求）；真实模式可切换 `--mode dev`（OpenAI 兼容）与 `--mode local`（Ollama `qwen2.5:3b`）；无真实 key 时用本地假 OpenAI 兼容 endpoint 证明 `dev` 分支（请求命中假 endpoint、`llmMode=dev`）；`.env.example` 与 `bootstrap_env.py` 生成的默认 `.env` 不启用飞书、不带激活占位 API key；`FeishuLongConnectionClient` 将 `replace-with-*` 凭据视为空白（回环 WARN 不启 SDK `start()`，非回环按既有 blocker 拒启）。
2. **90 秒主场景**：新增 `scripts/aftercare_p0_demo.py`，默认 `demo`、仅回环、纯 Python stdlib、可重复执行，走完：复位 seed → buyer/agent 登录 → 买家 chat「订单 90001 我要申请退款，商品有质量问题」→ `applyRefund` 工具结果 `PENDING_APPROVAL`（非 `PROCESSING`）→ 坐席 `GET /api/v1/support/ops/refunds/pending` 见 90001 `PENDING_REVIEW` → 坐席 `APPROVE` 返回 `PROCESSING` → 审计存在 `REFUND_APPROVED` 且 `actorAuthenticated=true`（agent 身份）→ 买家读回 `refundReview=RELEASED`、`payoutBoundary=PAYMENT_CHANNEL`；产出 `elapsed_seconds` 且实测 ≤ 90s；不真退款、不发邮件/飞书/webhook、不调用外部模型；重复运行第二次仍通过。
3. **README 首屏**：在「## ⚡ 60 秒速览」之前新增区块：`python scripts/aftercare_p0_demo.py --up` 一键命令；默认 `demo` 无需真实模型/凭据；`--mode dev` 需 `SHOPPILOT_LLM_API_KEY`（缺/占位拒启）与 `--mode local`（Ollama `qwen2.5:3b`）；前置（Docker Compose、Python 3.11+、Ollama `bge-m3` 或 embedding sidecar）；90 秒主场景简述与证据链接；保持 `verify_doc_truth.py` 全过。
4. **一键运行**：`python scripts/aftercare_p0_demo.py --up --mode demo` 一条命令完成 bootstrap env → `docker compose --profile full up -d --build --wait`（demo）→ 等 readiness → 跑主场景 → 退出 0；输出 `http://127.0.0.1:8082/` 与场景摘要；90 秒从场景开始计时（不含首次镜像构建/冷启动）；stack 已起时可省 `--up`。

## 2. Allowed paths（逐条字面枚举；扩范围先停下问）

1. `plans/281-aftercare-p0-demo.md`（新增）
2. `.env.example`
3. `scripts/bootstrap_env.py`
4. `shoppilot-gateway/src/main/resources/application.yml`
5. `shoppilot-gateway/src/main/java/com/shoppilot/gateway/llm/LlmGateway.java`
6. `shoppilot-gateway/src/main/java/com/shoppilot/gateway/llm/LlmModeGuard.java`（新增）
7. `shoppilot-gateway/src/main/java/com/shoppilot/gateway/channel/FeishuLongConnectionClient.java`
8. `scripts/aftercare_p0_demo.py`（新增）
9. `scripts/verify_aftercare_p0_demo.py`（新增）
10. `shoppilot-gateway/src/test/java/com/shoppilot/gateway/llm/LlmModeGuardTest.java`（新增）
11. `shoppilot-gateway/src/test/java/com/shoppilot/gateway/channel/FeishuLongConnectionClientJvmTest.java`
12. `README.md`
13. `docs/EVIDENCE.md`
14. `docs/STATUS.md`（仅由 `python scripts/gen_status.py` 重新生成）
15. `docs/TUNING_PLAN.md`（仅测试数/套件数同步）
16. `.github/workflows/ci-subset.yml`
17. `eval/results/aftercare-p0-demo/evidence.json`（新增）
18. `eval/results/aftercare-p0-demo/report.md`（新增）

## 3. Acceptance criteria（AC1–AC12）

- **AC1（默认 Mock 安全）**：未设置 `SHOPPILOT_LLM_MODE` 时网关以 `demo` 启动；`GET /api/v1/support/ops/switches`（有效 JWT）返回 `llmMode="demo"`、`llmBaseUrl="mock://none"`；`shoppilot_llm_calls_total` 仅出现 `mode="demo"`；不构造 `OpenAiCompatibleLlmClient`/`OllamaLlmClient`，无任何外呼。（证据：`LlmModeGuardTest` / 活体 `/switches`。）
- **AC2（无凭据不外部调用）**：`SHOPPILOT_LLM_MODE=dev` + `SHOPPILOT_LLM_API_KEY` 为空/空白/`sk-replace-me`/`replace-with-*`（或 `SHOPPILOT_LLM_BASE_URL` 为空）时，网关启动失败且错误信息包含 `SHOPPILOT_LLM_API_KEY`（或 `SHOPPILOT_LLM_BASE_URL`）与 `dev`；本地假 OpenAI endpoint 收到 0 个请求；`python scripts/aftercare_p0_demo.py --up --mode dev` 在缺 key 时 exit 2 且不启动 compose。（证据：JVM 测试 + Python 测试。）
- **AC3（真实模型分支可证明且不要求真模型在线）**：以 `SHOPPILOT_LLM_MODE=dev`、非占位假 key、`SHOPPILOT_LLM_BASE_URL=http://127.0.0.1:<fake-port>/v1` 启动/构造 `LlmGateway` 并调用一次 `complete`：假 endpoint 收到 `POST /v1/chat/completions`（Bearer 头正确），`gateway.mode()=="dev"`，指标 `shoppilot_llm_calls_total{mode="dev"}` 递增；全程无真实外网。（证据：`LlmModeGuardTest` 用 `com.sun.net.httpserver.HttpServer`。）
- **AC4（默认模板无外部副作用触发）**：从 `.env.example` 执行 `python scripts/bootstrap_env.py --force` 生成的默认 `.env`：`SHOPPILOT_LLM_MODE=demo`；无激活的 `sk-replace-me`；`SHOPPILOT_IM_FEISHU_ENABLED=false`（或不含占位凭据）；用该 env 启动网关不会向任何非回环地址发起 LLM/飞书/webhook 调用。（证据：`verify_aftercare_p0_demo.py` 对模板/生成结果断言 + 启动日志/假端点零请求。）
- **AC5（飞书占位凭据守卫）**：`FeishuLongConnectionClient` 将 `replace-with-*` 的 appId/appSecret 视为空白：回环上仅告警、不调用 SDK `start()`；非回环上按既有 startup blocker 拒启。（证据：`FeishuLongConnectionClientJvmTest` 新增用例。）
- **AC6（90 秒主场景）**：在就绪栈上执行 `python scripts/aftercare_p0_demo.py --mode demo`：退出 0；步骤依次完成并断言：① 复位 seed 成功（`POST :8091/api/admin/demo/reset`）；② buyer/agent 登录成功；③ 买家 chat「订单 90001 我要申请退款，商品有质量问题」返回 `applyRefund` 工具结果 `PENDING_APPROVAL`（非 `PROCESSING`）；④ 坐席 `GET /api/v1/support/ops/refunds/pending` 看到 90001 为 `PENDING_REVIEW`；⑤ 坐席 `APPROVE` 后返回 `PROCESSING`；⑥ 审计存在 `REFUND_APPROVED` 且 `actorAuthenticated=true`（agent 身份）；⑦ 买家 `GET /api/v1/support/orders/mine/90001` 返回 `refundReview=RELEASED`、`payoutBoundary=PAYMENT_CHANNEL`；⑧ 输出并写入 `elapsed_seconds`，**实测 ≤ 90s**；重复运行第二次仍通过（唯一 idempotency token + reset）。（证据：`eval/results/aftercare-p0-demo/evidence.json` + `report.md`。）
- **AC7（一键运行）**：在满足前置（Docker Compose + Ollama `bge-m3` 或 sidecar）的机器上，`python scripts/aftercare_p0_demo.py --up --mode demo` 一条命令完成：bootstrap env → compose full up（demo 模式）→ 等 readiness → 跑 AC6 场景 → 退出 0；输出产品入口 `http://127.0.0.1:8082/` 与场景摘要。**90 秒从场景开始计时（不含首次镜像构建/冷启动）**。stack 已起时可省略 `--up`。
- **AC8（真实模式演示开关）**：`--mode dev` 走 `SHOPPILOT_LLM_MODE=dev`，缺/占位 key 预检 exit 2；有 key 时容器/网关以 dev 启动并在 `/switches` 报告 `llmMode=dev`、`llmBaseUrl` 与配置一致，证据记录 `requested_mode/effective_mode`。`--mode local` 使用 Ollama `qwen2.5:3b`（预检 Ollama/model，不联网，不回落 dev）。
- **AC9（README 首屏）**：`README.md` 顶部（`## ⚡ 60 秒速览` 之前）出现清晰区块，至少含：`python scripts/aftercare_p0_demo.py --up` 一键命令；默认 `demo`（无需真实模型/凭据）；`--mode dev`（需 `SHOPPILOT_LLM_API_KEY`，缺/占位拒绝启动）与 `--mode local`（Ollama `qwen2.5:3b`）；前置（Docker Compose、Python 3.11+、Ollama `bge-m3` 或 sidecar）；90 秒主场景简述与证据链接。保持 `verify_doc_truth.py` 所有锚点与数字一致。
- **AC10（证据与诚实边界）**：`eval/results/aftercare-p0-demo/evidence.json` 含 `headSha`、`generatedAt`、`mode`、`steps[]`、`elapsedSeconds`（≤90）、`ok:true`，不含任何 token/口令/手机号/详细地址；`report.md` 与 `docs/EVIDENCE.md` 如实标注「demo 模式 / 合成数据 / 未真退款 / 未发邮件 / 未连外部模型（如未跑真实模式）」，不得把假 endpoint 说成真实模型质量证据。
- **AC11（回归/门禁）**：全量 `.\mvnw.cmd -B -ntp verify`（或 Linux 等价）BUILD SUCCESS、0 failures；`python scripts/verify_aftercare_p0_demo.py -v`、`python scripts/verify_doc_truth.py`、`python scripts/gen_status.py --check`、`python scripts/check_coverage.py`、`python scripts/verify_aftercare_live_demo.py`、`python scripts/b32_aftercare_live_demo.py --no-open --port 0 --selfcheck` 全过；`pwsh -NoProfile -File scripts/check-ps-syntax.ps1`（有 pwsh 时）通过；CI 前端构建/vitest 不回归；`git diff --check` 干净。
- **AC12（范围与禁令）**：`git diff origin/main...HEAD --name-only` 仅包含 2.2 所列路径；不真发邮件/外部消息、不调用真实支付/退款、不部署/打 tag/发布；不删/弱化断言、不跳测试、不关 lint/typecheck；`git status --short` 干净；证据绑定最终 HEAD SHA。

## 4. Verification commands（实现方与独立 Verifier 亲手重跑）

```powershell
git status --short
git diff --check
git diff origin/main...HEAD --name-only

.\mvnw.cmd -B -ntp -pl shoppilot-gateway -am test -Dtest=LlmModeGuardTest,FeishuLongConnectionClientJvmTest,ConfigValidationTest -Dsurefire.failIfNoSpecifiedTests=false
.\mvnw.cmd -B -ntp verify          # 或 bash ./mvnw -B -ntp verify

python scripts/verify_aftercare_p0_demo.py -v
python scripts/verify_aftercare_live_demo.py
python scripts/b32_aftercare_live_demo.py --no-open --port 0 --selfcheck
python scripts/gen_status.py --check
python scripts/verify_doc_truth.py
python scripts/check_coverage.py
python scripts/check_doc_links.py
pwsh -NoProfile -File scripts/check-ps-syntax.ps1   # 无 pwsh 时记录 SKIP 原因

# 前端门禁（本地有 Node 时；CI 也会跑）：frontend-buyer/ 与 frontend-workspace/ 分别
# npm ci; npm run typecheck; npm run build; npm test

python scripts/aftercare_p0_demo.py --up --mode demo --evidence eval/results/aftercare-p0-demo/evidence.json
python scripts/aftercare_p0_demo.py --mode demo --evidence eval/results/aftercare-p0-demo/evidence.json
# 断言 evidence.json: ok=true 且 elapsed_seconds <= 90

python scripts/aftercare_p0_demo.py --up --mode dev    # 期望 exit 2，信息含 SHOPPILOT_LLM_API_KEY，且未启动 compose
```

## 5. Forbidden（硬禁令）

- 不真发邮件（不引入 SMTP/邮件发送；保持 email → 回执工单）。
- 不真发外部消息：不启用/连接飞书（`SHOPPILOT_IM_FEISHU_ENABLED` 默认 false；占位凭据不得触发 SDK 连接）；不向外部 webhook POST（`SHOPPILOT_OUTBOUND_ALLOWLIST` 保持默认空）。
- 不调用真实支付/退款渠道；退款只走 biz-mock H2 的 `PENDING_REVIEW→PROCESSING` 状态迁移 + 审计，不新增支付 API、不发起外部资金动作。
- 不在默认/缺省/占位凭据下调用外部模型；不把 `sk-replace-me`/空 key 当有效凭据；不静默把 `dev` 降级成 `local` 或反过来。
- 不部署、不发布、不打 tag、不 push main、不合并 PR 到 main（Implementer 独立分支 + 开 PR；PR 标注「未经 Shing 批准不合并」）。
- 不改无关模块（`frontend-*`、`shoppilot-biz-mock`、`shoppilot-ticket`、`shoppilot-tool-api` 等不在 Allowed paths 内）；不改 `CONTEXT.md` 术语或 ADR 结论。
- 不改验收判据/阈值/gold/指标分母来变绿；不删除/弱化断言、不跳测试不记录、不关 lint/typecheck、不伪装 SKIP 为 PASS。
- 不提交真实密钥/token/口令/PII；证据/日志不得含密钥、完整手机号、详细地址。
- 不移动/重命名/删除历史证据目录；不提交/不删除根目录 `ShopPilot-项目梳理-20260913.md` 过期快照；不清理 `target/`、`.tools/`、`.venv-loadtest/`、`.workbuddy/`、`__pycache__/`。
- 不把 `demo` 模板、假 endpoint 或静态 fixture 的结果宣称为真实模型质量、真实外发或真实退款证据。

## 6. 失败路径与降级/报错口径

| 触发条件 | 期望行为 | 出口/信息 |
| --- | --- | --- |
| `SHOPPILOT_LLM_MODE=dev` 且 `SHOPPILOT_LLM_API_KEY` 缺失/空白/`sk-replace-me`/`replace-with-*` | 网关启动 fail-fast；`aftercare_p0_demo.py --up --mode dev` 预检 exit 2，不启 compose、不建任何客户端 | 错误点名 `SHOPPILOT_LLM_API_KEY`、`dev` 与补救：配置真实 key 或改用 `SHOPPILOT_LLM_MODE=demo` |
| `SHOPPILOT_LLM_MODE=dev` 且 `SHOPPILOT_LLM_BASE_URL` 为空 | 网关启动 fail-fast；同上 | 错误点名 `SHOPPILOT_LLM_BASE_URL` |
| `SHOPPILOT_LLM_MODE=dev`，key 有效但上游 401/超时/不可用 | 保持既有降级：Agent 返回降级/工单，不假成功、不回落 local | 既有 `fallbackReason`（如 `LLM_TIMEOUT`/`LLM_UNAVAILABLE`）与工单 |
| `--mode local` 但 Ollama 未起/无 `qwen2.5:3b`（`--up`） | 预检 exit 2，提示 `ollama pull qwen2.5:3b` 或改用 demo | 不启动栈；不联网到云端 |
| 默认 `demo` 且无任何 key | 正常启动，不调用模型；忽略 key 占位值 | `/switches` 报 `llmMode=demo`、`llmBaseUrl=mock://none` |
| 飞书 enabled 但 appId/secret 为空/占位 | 回环：WARN 并跳过 SDK 启动；非回环：拒绝启动 | 现有 `FeishuLongConnectionClient` 文案；不产生外连 |
| 缺 Docker / Ollama / `bge-m3`（`--up`） | exit 2，列出缺失项与安装提示 | 提示 Docker Compose、Ollama `bge-m3`、`SHOPPILOT_EMBEDDING_SIDECAR_URL` 备选 |
| stack 未就绪/超时 | exit 1，输出最后一次健康探测与日志位置 | 不写 PASS 证据 |
| 90 秒预算超时（demo 档） | exit 1，证据如实记录 `elapsed_seconds>90`、`ok:false` | 不得四舍五入/隐藏超时 |
| 场景需 `--base-url` 非回环 | 默认拒绝（exit 2），防止意外外发 | 提示仅允许 `127.0.0.1`/`localhost` |
| 场景运行时缺少 `SHOPPILOT_IDENTITY_DEMO_PASSWORD` / `SHOPPILOT_INTERNAL_TOKEN` | exit 2，列出缺的变量名（不打印值） | 提示先跑 `python scripts/bootstrap_env.py` |

## 7. 明确不纳入本批

邮件真发、CSAT、公网部署、真实支付渠道、飞书真实连接、`AftercareProposalService` 只读提案链在 demo 档的三步工具编排（G5，需另开契约扩大范围）。

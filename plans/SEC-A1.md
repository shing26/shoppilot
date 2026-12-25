# SEC-A1 契约：Aftercare 退款审批 maker-checker（安全修复批次A）

- 分支：`shing26/sec-a1-refund-maker-checker`
- 基线：`ac60f59819942d553f3ea3d218ba898d4681efbf`（ShopPilot `main`）
- 来源：Shing 2026-12-25 12:24 批准只做安全修复批次 A；分诊 item 274；报告 `six-repo-security-triage.md` §3 P2-1。
- Implementer：独立 Codex worker（本分支工作）
- Verifier：独立 Codex 会话（非实现者），在验收 HEAD 亲跑验证
- 状态：**已冻结**（2026-12-25）

> 派工消息所写 `~/workspace/orca-security-triage/派工契约-安全修复批次A-2026-12-25.md` 在 Scout 侧；本机未找到该路径，本契约依据派工正文 + 分诊报告 §3 P2-1 冻结。若 Scout 侧有不同版本须先停手澄清。

## 选定方案（二选一）

- 采用：**review 拒绝同一 actor 自批**（不选「AGENT 强制 ADMIN 复核」）。
- 理由：自批拒绝对 AGENT/ADMIN 一律生效，不留 ADMIN 自批或角色组合绕道；规则单一、可测试，且与验收「同 actor 403、不同 actor 200」直接对应。

## 任务

1. **记录提交人**：`applyRefund` 受理时记录提交人 actor（已验签身份：username 优先，其次 accountId，最后 customerId；不得取请求体或客户端自报头）。
   - 网关 `BizMockClient` 调 biz-mock 工具端点时转发 `X-Actor` / `X-Actor-Authenticated=true`（来源 `TenantContext` 已验签身份）。
   - 退款记录持久化提交人：`refunds` 表新增提交人列，H2 与 PostgreSQL 迁移同步。
2. **maker-checker**：biz-mock 审核（`POST /api/refunds/{refundId}/review`，网关 `POST /api/v1/support/ops/refunds/{refundId}/review`）比较已认证 review actor 与提交人；相同则返回 **403**，且不得迁移退款状态、写审计、触发 outbox/回滚。
3. **不同 actor**：审核行为保持原状（APPROVE → PROCESSING 200；REJECT → REJECTED 200）。
4. **审计/留痕**：提交人与审核人可追溯；审核审计 detail 可带提交人（不得输出敏感信息）。
5. **测试**：新增集成测试覆盖同 actor 403、不同 actor 200（含状态未变校验）；既有退款测试里申请与审核共用 `X-Actor` 的夹具改为不同 actor，不删除、不弱化既有断言。

## Allowed paths

只按字面枚举执行；扩范围先停下回报，不得用「语义属于同一件事」自行放宽。

- `plans/SEC-A1.md`（本契约）
- `.scratch/shoppilot-mvp/issues/`（如需新增本票）
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/agent/BizMockClient.java`
- `shoppilot-gateway/src/main/java/com/shoppilot/gateway/web/OpsController.java`（仅在需要明确 403 传递/错误语义时）
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/domain/Refund.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/service/BizMockService.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/RefundReviewController.java`
- `shoppilot-biz-mock/src/main/java/com/shoppilot/bizmock/web/ToolController.java`（仅在需要提交人身份校验时）
- `shoppilot-biz-mock/src/main/resources/db/migration/V17__refund_submitter.sql`（新增）
- `shoppilot-biz-mock/src/main/resources/db/migration-postgresql/V17__refund_submitter.sql`（新增）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundReviewTest.java`
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundInvariantTest.java`（仅同步 actor 夹具）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundOperationsTest.java`（仅同步 actor 夹具）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/RefundProposalToolTest.java`（仅同步 actor 夹具，如受影响）
- `shoppilot-biz-mock/src/test/java/com/shoppilot/bizmock/refundoutbox/RefundWorkItemOutboxTest.java`（仅同步 actor 夹具，如受影响）
- `shoppilot-gateway/src/test/java/com/shoppilot/gateway/**`（仅新增/同步相关测试）
- `docs/CODE_MAP.md`、`docs/EVIDENCE.md`（仅当仓库流程要求登记时）
- `docs/STATUS.md`（`python scripts/gen_status.py` 生成；仅测试数/覆盖率机械更新，修订 1）
- `README.md`（仅 JVM 测试数/suite 数等机械计数，修订 2）
- `docs/TUNING_PLAN.md`（仅 JVM 测试数/suite 数机械计数，修订 2）

## Acceptance criteria

- **AC1**：申请退款后 DB 的退款记录带提交人（等于申请时已验签 actor，非请求体/自报头）。
- **AC2**：同一 actor 申请后审核（APPROVE）返回 403，退款仍为 `PENDING_REVIEW`、订单仍 `REFUNDING`，审计不新增 `REFUND_APPROVED`。
- **AC3**：不同 actor 审核 APPROVE 返回 200，退款转 `PROCESSING`；REJECT 返回 200，退款转 `REJECTED`。
- **AC4**：网关工具转发确实带 `X-Actor`/`X-Actor-Authenticated=true`（有测试或证据）。
- **AC5**：H2 与 PostgreSQL 迁移文件齐全；`ddl-auto: validate` 下应用可启动、测试通过。
- **AC6**：相关集成测试全绿；全仓 `.\mvnw.cmd -B -ntp verify` 全绿（贴命令与末尾结果）；`git diff --check` 干净。
- **AC7**：由独立 Codex 会话（Verifier，非实现者）在验收 HEAD 上亲跑最窄相关测试与全量验证，结论 PASS/FAIL 与证据包落 item（HEAD SHA + `git status --short`）。
- **AC8**：独立分支 + PR；不合并、不发布、不部署、不删分支。

## Verification commands

实现方与 Verifier 均按此执行（Verifier 亲自重跑，不采信实现方自评）：

```powershell
.\mvnw.cmd -B -ntp -pl shoppilot-biz-mock -am test -Dtest=RefundReviewTest -Dsurefire.failIfNoSpecifiedTests=false
.\mvnw.cmd -B -ntp verify
git diff --check
git status --short
```

窄测如受 `-am` 与 `-Dtest` 在其它模块无匹配用例影响，可使用仓库既有等价写法，但必须在证据里原样贴出命令与结果。

## Forbidden

- 不合并、不发布、不部署、不删分支；不推送 tag。
- 不动批次 B/C（Tomcat、certifi、compose 端口、body-parser/ws 等）。
- 不放宽/删除/跳过既有测试断言来换通过；不关 lint/typecheck。
- 不读取/输出密钥；不把凭据写进仓库。
- 不改无关模块、不重构无关代码；不修改 CONTEXT/ADR 结论。
- 不直接 push main/master。

## 签收门

- 合并须等 Shing 看证据后批准，且批准先落 item；不部署、不发布、不删分支。
- 本批只做批次 A 的 Aftercare 这一项（一仓一 PR）。

## 修订记录

- **修订 1（2026-12-25）**：PR #42 CI 的 `Coverage ratchet + status/compose checks (0-token)` 报
  `STATUS.md is stale`（测试数 1169→1176、201→202 suites，覆盖率随新增测试变化）。按仓库
  `AGENTS.md` 收尾流程以 `python scripts/gen_status.py` 重新生成 `docs/STATUS.md`，并将
  `docs/STATUS.md` 补入 Allowed paths；其余契约项不变。
- **修订 2（2026-12-25）**：rebase 到 main `b3c0798` 后全量 verify 为 1206 tests / 208 suites，
  `verify_doc_truth.py` 报 README（badge、CI 段、复现段）与 `docs/TUNING_PLAN.md` 的测试数仍写
  1199/207。按仓库「文档真值」门禁机械更新计数为 1206/208（biz-mock 184、gateway 945），
  并将 `README.md`（仅测试数）与 `docs/TUNING_PLAN.md`（仅机械计数）补入 Allowed paths；其余契约项不变。

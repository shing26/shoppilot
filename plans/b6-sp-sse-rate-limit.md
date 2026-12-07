# B6-SP 验收契约：买家端接住 SSE `rate_limited` 与 `status.state=ABORTED`

- Task ID: `b6-sp-ratelimit`（item 132）
- Status: done（2026-12-07；独立 Verifier PASS；PR #16 合并 → main `81542232`）
- 冻结日期: 2026-12-07（契约 v1.0）
- base: `89780aa955bc451810857f9b18ccfde04c3c4de9`
- 性质: 回归修复：限流与编排中断都表现为「没有 `done`」，客户端此前统一落成
  「这次没有收到完整回答」，用户看不出具体原因。

## 背景证据（base 实测）

- `README.md` SSE 事件契约含 `rate_limited`；客户端判定失败的唯一依据是「没收到 `done`」。
- `SseEventSink.rateLimited(...)` 发 `rate_limited` 帧，带 `retryAfterMs`、`message`。
- `ChatController` 限流路径：`fallback(RATE_LIMITED)` → `rate_limited` → complete，**没有 `done`**。
- `SseEventSink.aborted(...)` 发 `status` 帧，`state=ABORTED`、`label=本轮中断`、`detail=原因`。
- `frontend-buyer/src/api.ts` 没有 `rate_limited` 分支；`status` 只读 `label`。
- `frontend-buyer/src/lib/chat.ts` 的 `complete===false` 统一写通用失败文案。

## Allowed paths

- `frontend-buyer/src/api.ts`
- `frontend-buyer/src/lib/chat.ts`
- `frontend-buyer/src/lib/sse.test.ts`
- `frontend-buyer/src/lib/chat.test.ts`
- `plans/b6-sp-sse-rate-limit.md`
- `shoppilot-gateway/src/main/resources/static/buyer/**`（仅 `npm run build` 产物）

## Acceptance criteria

1. **解析**：`api.ts` 解析 `rate_limited`，收集 `retryAfterMs`（数字，非法值归 0）与
   `message`（字符串，缺省空串），响应体新增 `rateLimited`（无帧为 `null`）。
   `status.state==="ABORTED"` 时收集 `label`/`detail`，响应体新增 `aborted`（无帧为 `null`）；
   该帧仍可进入 trace，但不得被当作普通状态文案重复显示错误。
2. **限流文案**：`complete===false` 且存在 `rateLimited` 时，`text` 用服务端 `message`
   （空时用「请求过于频繁，请稍后重试。」），`retryAfterMs>0` 时附「约 N 秒后可重试」
   （N = ceil(ms/1000)，至少 1）；不得落通用「没有收到完整回答」。
3. **中断文案**：`complete===false` 且存在 `aborted` 时，`text` 用 `label`
   （默认「本轮中断」）并附非空 `detail`，`note` 提示可重试；不得落通用失败文案。
4. **优先级**：`complete===false` 时 rateLimited > aborted > 通用失败；
   `complete===true` 保持成功路径，即使途中出现过 `rate_limited` 也不判失败。
5. **工单语义不变**：有 `ticketId` 时仍按现有逻辑提示已转人工；限流文案不伪造工单号。
6. **测试**：两个测试文件各自扩展用例，不删改弱化既有断言。
7. **行为级红**：临时还原 `api.ts`/`chat.ts` 到 base（保留测试与导出）时，新增用例必须
   因行为原因失败；恢复后全绿。
8. **门禁**：`npm ci && npm run test && npm run typecheck && npm run build`，
   构建产物提交后第二次构建 `git status --porcelain` 为空；`static/workspace/**` 无改动。

## Verification commands

```bash
cd frontend-buyer
npm ci
npm run test
npm run typecheck
npm run build
git status --porcelain
```

## 实现记录

- `api.ts`：新增 `RateLimitedFrame` / `AbortedFrame`；`status` 分支在 `state==="ABORTED"`
  时记 `aborted`，`label` 照旧进 trace；新增 `rate_limited` 分支；响应体带
  `rateLimited` / `aborted`，无帧为 `null`。
- `chat.ts`：`AnswerOutcome.body` 增加两个可选字段；`complete===false` 分支按
  rateLimited > aborted > 通用失败取文案；限流秒数 `Math.max(1, Math.ceil(ms/1000))`。
- `sse.test.ts`：+4 用例（rate_limited 解析、非法值归零、ABORTED 解析且进 trace、
  普通 status / 无帧为 null）。
- `chat.test.ts`：+8 用例（限流文案与秒数、空 message 兜底、不足 1 秒、中断文案、
  空 label/detail、优先级、done 优先、rate_limited 流端到端）。

### 行为级红

- 临时用 `git show 89780aa:...` 还原 `api.ts` 与 `chat.ts`（保留测试与导出）后：
  `Test Files 2 failed | 7 passed (9)`，`Tests 11 failed | 79 passed (90)`。
- 失败原因全部为行为差异：`rateLimited`/`aborted` 为 `undefined`；
  收尾文案仍是「这次没有收到完整回答，可以重试，或直接转人工。」。
- 恢复实现后：`Test Files 9 passed (9)`，`Tests 90 passed (90)`。

## Handoff notes

### 关键决策

- **失败判据不变**：客户端判失败的唯一依据仍是「没收到 `done`」（`complete===false`）。
  `rateLimited` / `aborted` 只用于给这次失败补上具体原因，不改变成功/失败判定；
  `complete===true`（收到 `done`）仍走成功路径，即使途中出现过 `rate_limited` 也不判失败。
- **文案优先级**：`complete===false` 时按 `rateLimited` > `aborted` > 通用失败取文案。
  限流秒数 `Math.max(1, Math.ceil(ms/1000))`（至少 1，不出现「约 0 秒」）；
  `message` 为空才用固定兜底「请求过于频繁，请稍后重试。」，不自造工单号或「已转人工」。
- **解析容错**：`retryAfterMs` 仅接受有限的 `number` 且 `>0`，否则归 0（不传 NaN/负数）；
  `message` 非字符串归空串。`status.state==="ABORTED"` 的 `label` 照旧进 trace，
  `aborted` 的 label/detail 单独留给收尾文案，不重复显示成普通状态错误。
- **产物入库**：`npm run build` 的 `static/buyer/**` 随 PR 提交（契约 v1.1 补入 Allowed paths），
  两次构建后 `git status --porcelain` 均为空。

### 验证落点

- **行为级红**（独立复现）：把 `api.ts`、`chat.ts` 还原到 base `89780aa`（保留测试与导出）后
  `Test Files 2 failed | 7 passed (9)`、`Tests 11 failed | 79 passed (90)`，失败全为行为原因
  （`rateLimited`/`aborted` 为 `undefined`，文案仍落「这次没有收到完整回答…」）；恢复到 PR 后
  `Tests 90 passed (90)`。
- **门禁**（`frontend-buyer`）：`npm ci` ok；`npm run test` 9 files / 90 passed；
  `npm run typecheck` exit 0；`npm run build` exit 0；首次与第二次 build 后 `git status --porcelain` 均空。
  提交包与源码一致（`index.html` 引用 `assets/index-BkW4HEDw.js` + `assets/index-Ck7Q1plU.css`，
  旧 `index-Dvsv-WSs.js` 已删且无残留引用）。
- **CI**：PR #16 两检查 pass（`Build and JVM tests`、`Handoff golden set`），`headRefOid=89bb7fef`；
  合并提交 `81542232`，父提交 `89780aa` + `89bb7fef`。
- **独立 Verifier**：PASS，无整改项；未改代码、未合并、未关闭 PR（合并由所有者发起）。

### 三个现场追问

1. **兜底句归属**：限流 `message` 由服务端给，前端只在空时用固定兜底。若网关后续改文案或多语言，
   前端兜底句与服务端句会出现两种口吻——是否应把兜底句也纳入服务端 SSE 契约（或在契约注明前端兜底）？
2. **秒数上限**：`retryAfterMs` 目前不校验上界，若服务端给出异常大值（如数天），界面会出现巨大的
   「约 N 秒后可重试」——是否要在显示层加阈值（如超过 1 小时改说「稍后」）？
3. **detail 可见性**：`aborted.detail` 直接拼进买家可见文案，若其含内部标识（上游模型名、堆栈片段），
   是否会把技术细节泄漏给买家——是否需要白名单化或脱敏 `detail` 后再展示？

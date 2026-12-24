import {
  messageOf,
  notifyUnauthorizedOnce,
  refreshAccessToken,
  request,
  type ApiResult,
} from 'frontend-shared'
import type { Ticket } from './types'

/**
 * 与运维调试台同一套失败口径（`index.html` 的 `api()`，票 61 修过的那条）。
 *
 * <p>round36 / 票 151 起请求封装下沉到 `frontend-shared`：网络级失败（fetch reject）收进
 * 同一个出口，返回 `status: 0` 加一句为什么，不留下未捕获的 `Failed to fetch`。
 *
 * <p>票据 83 起**只有一种凭证**：坐席账号登录换来的令牌。
 * 此前这一层要同时带 {@code X-Ops-Token} 与自报坐席名——而自报的那个名字在网关侧
 * 会被令牌里的账号覆盖，页面上那个输入框其实已经不起作用了（ADR 0058 第 4 条）。
 * 留着它只会让人以为「改个名字就能换个人」。
 */
export { messageOf }
export type { ApiResult }

const BASE = '/api/v1/support/ops'

/**
 * 工作台能力名（票 221）。后端是唯一来源；前端只拿它决定入口可见性。
 * `tenants` 目前没有工作台入口，留给调试台/后续管理面，不在侧栏出现。
 */
export type Capability =
  | 'tickets'
  | 'conversations'
  | 'refunds'
  | 'knowledge'
  | 'quality'
  | 'operations'
  | 'channels'
  | 'tenants'
  | 'staff'

/** 登录态。票据 83 起它只有一件东西：登录换来的令牌。 */
export interface Session {
  token: string
  /** 账号主键；改密端点用它从令牌取账号，页面不传。旧存档可能没有。 */
  accountId?: string | null
  username: string
  role: string
  tenantId: string
  customerId: string | null
  /** 账号的展示名；登录与 demo-login 都会返回，旧存档可能没有。 */
  displayName?: string | null
  capabilities: Capability[]
}

export function api<T>(method: string, path: string, opts: { token?: string; body?: unknown } = {}): Promise<ApiResult<T>> {
  return request<T>(BASE + path, { ...opts, method })
}

/**
 * 一键体验登录（round37）：服务端用演示口令换真账号令牌，浏览器不接触口令。
 *
 * <p>端点同样只回环注册；非回环部署返回 404，页面回落为账号口令登录。
 */
export function demoLogin(tenantId: string, role: 'agent' | 'admin' | 'buyer'): Promise<ApiResult<Session>> {
  return request<Session>('/auth/demo-login', { method: 'POST', body: { tenantId, role } })
}

export interface BoundaryProbe {
  status: number
  code: string
  message: string
}

const BOUNDARY_WORKER = `
self.onmessage = async (event) => {
  const payload = event.data || {}
  try {
    const response = await fetch(payload.url, {
      headers: { Authorization: 'Bearer ' + payload.token },
    })
    const text = await response.text()
    let body = null
    try { body = JSON.parse(text) } catch (ignored) { body = null }
    self.postMessage({ status: response.status, body })
  } catch (error) {
    self.postMessage({ status: 0, body: null, error: String(error) })
  }
}
`

/**
 * 状态板右半（item 262）的真实 403 探针。
 *
 * <p>用一次性 Worker 拿着真实坐席令牌请求运营摘要，回传后端原始 HTTP 状态与错误码。
 * 预期的 403 是契约要求的拒绝回执，不该作为资源加载失败混进页面 console；Worker 内发请求
 * 既保持真实往返，也不污染页面控制台（页面仍显示真实 HTTP 403 回执）。
 */
export function probeOperationsBoundary(token: string): Promise<BoundaryProbe> {
  const unavailable: BoundaryProbe = { status: 0, code: '', message: '当前浏览器不支持边界探针' }
  if (typeof Worker === 'undefined' || typeof Blob === 'undefined' || typeof URL === 'undefined'
      || typeof URL.createObjectURL !== 'function' || typeof window === 'undefined') {
    return Promise.resolve(unavailable)
  }
  const endpoint = new URL('/api/v1/support/ops/operations/summary', window.location.origin).toString()
  let objectUrl = ''
  try {
    objectUrl = URL.createObjectURL(new Blob([BOUNDARY_WORKER], { type: 'application/javascript' }))
  } catch (ignored) {
    return Promise.resolve(unavailable)
  }
  return new Promise((resolve) => {
    const worker = new Worker(objectUrl)
    let settled = false
    let timer = 0
    const finish = (result: BoundaryProbe) => {
      if (settled) return
      settled = true
      window.clearTimeout(timer)
      try { worker.terminate() } catch (ignored) { /* already stopped */ }
      URL.revokeObjectURL(objectUrl)
      resolve(result)
    }
    timer = window.setTimeout(() => finish({ status: 0, code: '', message: '边界探针超时' }), 8000)
    worker.onmessage = (event) => {
      const data = (event.data ?? {}) as {
        status?: number
        body?: { code?: string; message?: string } | null
        error?: string
      }
      finish({
        status: Number(data.status) || 0,
        code: typeof data.body?.code === 'string' ? data.body.code : '',
        message: typeof data.body?.message === 'string' ? data.body.message : (data.error ?? ''),
      })
    }
    worker.onerror = (event) => finish({ status: 0, code: '', message: event.message || '边界探针执行失败' })
    worker.postMessage({ url: endpoint, token })
  })
}

/**
 * 队列列表。
 *
 * <p>三种失败各有各的处置，所以它们都必须原样回到调用方：**0** 是「读不到网关」、
 * **401/403** 是「凭证不对」、**其余非 2xx** 是下游的问题。三者混成一句「加载失败」
 * 就是调试台那轮修掉的毛病。
 */
export function listTickets(queue: string, session: Session): Promise<ApiResult<Ticket[]>> {
  const query = queue && queue !== 'ALL' ? `?queue=${encodeURIComponent(queue)}` : ''
  return api<Ticket[]>('GET', `/tickets${query}`, { token: session.token })
}

/** 领取。204 领到、409 已被别人领走、404 不存在或不是本店的（工单服务侧保证）。 */
export function claimTicket(id: string, session: Session): Promise<ApiResult<unknown>> {
  return api<unknown>('POST', `/tickets/${encodeURIComponent(id)}/claim`, { token: session.token })
}

export function releaseTicket(id: string, session: Session): Promise<ApiResult<unknown>> {
  return api<unknown>('POST', `/tickets/${encodeURIComponent(id)}/release`, { token: session.token })
}

export function resolveTicket(id: string, session: Session, note: string): Promise<ApiResult<unknown>> {
  return api<unknown>('POST', `/tickets/${encodeURIComponent(id)}/resolve`, { token: session.token, body: { note } })
}

/**
 * 登录：账号换令牌。
 *
 * <p>走 `/auth/login` 而不是 ops 前缀下的路径——登录面本来就在 `/auth/` 下，
 * 而 `AuthFilter` 对那个前缀整体放行（登录页拿不到令牌）。
 *
 * <p>失败 401，文案由网关给（用户不存在与口令错是同一句，见 biz-mock 侧的口径）。
 */
export async function login(tenantId: string, username: string, password: string): Promise<ApiResult<Session>> {
  let res: Response
  try {
    res = await fetch('/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tenantId, username, password }),
    })
  } catch (unreachable) {
    const reason = unreachable instanceof Error ? unreachable.message : 'network error'
    return { status: 0, body: { message: `网关不可达（${reason}）` } }
  }
  const text = await res.text()
  try {
    return { status: res.status, body: (text ? JSON.parse(text) : {}) as Session }
  } catch (badJson) {
    return { status: res.status, body: { message: text || '响应不是 JSON' } }
  }
}

/**
 * 取下游给的一句话（若有）。
 *
 * <p>单独一个函数而不是让每个调用点 cast：body 是 `T | { message? }`，
 * 散着写就会出现三处各写一遍的类型断言——那种地方迟早漏一处，而漏的那处编译不出来。
 */
/** 把一次动作的结果翻成人话。调用方直接展示，不要各自写一遍 if。 */
export function describe(result: ApiResult<unknown>, done: string): string {
  if (result.status === 0) return messageOf(result.body) ?? '网关不可达'
  if (result.status === 401) return '登录已失效，请重新登录'
  if (result.status === 403) return messageOf(result.body) ?? '这个账号没有访问该功能的权限'
  if (result.status === 409) return '这张单现在不在你手上（已被别人领走或已结单）'
  if (result.status === 404) return '这张单不存在或不属于本店'
  if (result.status >= 200 && result.status < 300) return done
  return messageOf(result.body) ?? `动作失败（HTTP ${result.status}）`
}

// ── 退款审核（B3 / ADR 0063）────────────────────────────────────────────────

/** 退款审核队列里的一项。 */
export interface RefundItem {
  refundId: number
  orderNo: string
  tenantId: string
  customerId: string
  amountFen: number
  reason: string
  status: string
}

/** 退款审核结果。 */
export interface RefundReviewResult {
  status: string
  payload?: {
    refundId: number
    status: string
    orderNo: string
  }
}

/** 读退款审核队列。B3 起只允许坐席/管理员账号。 */
export function listPendingRefunds(session: Session): Promise<ApiResult<RefundItem[]>> {
  return api<RefundItem[]>('GET', '/refunds/pending', { token: session.token })
}

// ── 渠道连接（票 173）────────────────────────────────────────────────────

export interface ChannelConnection {
  type: string
  enabled: boolean
  appId: string
  tenant: string
  customer: string
  source: string
  restartRequired: boolean
  /** round56 票 225 / ADR 0087：APPLIED / RESTART_REQUIRED / ROLLED_BACK / DISABLED */
  state: string
  message: string
}

export interface ChannelList {
  channels: ChannelConnection[]
}

export interface ChannelProbe {
  ok: boolean
  message: string
}

export interface ChannelSaveResult {
  saved: boolean
  applied: boolean
  state: string
  restartRequired: boolean
  message: string
  enabled: boolean
}

export function listChannels(session: Session): Promise<ApiResult<ChannelList>> {
  return api<ChannelList>('GET', '/channels', { token: session.token })
}

export function testFeishu(
  session: Session,
  appId: string,
  appSecret: string,
): Promise<ApiResult<ChannelProbe>> {
  return api<ChannelProbe>('POST', '/channels/feishu/test', {
    token: session.token,
    body: { appId, appSecret },
  })
}

export interface FeishuUpdate {
  enabled: boolean
  appId: string
  appSecret: string
  tenant: string
  customer: string
  identityFile: string
}

export function saveFeishu(session: Session, update: FeishuUpdate): Promise<ApiResult<ChannelSaveResult>> {
  return api<ChannelSaveResult>('PUT', '/channels/feishu', { token: session.token, body: update })
}

export interface WebhookProbeResult {
  ok: boolean
  status?: number
  message: string
}

/** 管理面「测试 webhook」：与真实投递共用 SSRF 策略，只发固定探测负载。 */
export function testWebhook(session: Session, url: string): Promise<ApiResult<WebhookProbeResult>> {
  return api<WebhookProbeResult>('POST', '/channels/webhook/test', {
    token: session.token,
    body: { url },
  })
}

// ── 渠道会话收件箱（票 175）────────────────────────────────────────────────

export interface ChannelMessage {
  role: string
  text: string
  at: string
}

export interface ChannelConversation {
  conversationId: string
  channel: string
  tenantId: string
  customerId: string
  status: string
  assignee: string | null
  unread: number
  messages: ChannelMessage[]
  lastMessage: string
  lastAt: string
  handoffTicketId: string | null
}

/** 坐席 Copilot 引用依据（AC-COPILOT-1）：政策条款或订单事实均带出处。 */
export interface CopilotCitation {
  kind: 'POLICY' | 'ORDER_FACT'
  ruleId: string
  heading: string
  doc: string
  orderNo: string
  field: string
  value: string
  source: string
}

export interface CopilotSuggestion {
  summary: string
  slots: Record<string, MemorySlot>
  draft: string
  draftId: string
  citations: CopilotCitation[]
  degraded: boolean
  degradedReason: string
}

export interface TakeoverResult {
  conversation: ChannelConversation
  noticeSent?: boolean
  copilot?: CopilotSuggestion
}

export function listChannelConversations(
  session: Session,
): Promise<ApiResult<{ conversations: ChannelConversation[] }>> {
  return api<{ conversations: ChannelConversation[] }>('GET', '/channel-conversations', {
    token: session.token,
  })
}

export interface ChannelPushSubscription {
  endpoint: string
  p256dh: string
  auth: string
}

export function channelPushPublicKey(
  session: Session,
): Promise<ApiResult<{ publicKey: string }>> {
  return api<{ publicKey: string }>('GET', '/channel-notifications/public-key', { token: session.token })
}

export function subscribeChannelPush(
  session: Session,
  subscription: ChannelPushSubscription,
): Promise<ApiResult<{ subscribed: boolean }>> {
  return api('POST', '/channel-notifications/subscribe', {
    token: session.token,
    body: subscription,
  })
}

export function unsubscribeChannelPush(
  session: Session,
  endpoint: string,
): Promise<ApiResult<{ subscribed: boolean }>> {
  return api('POST', '/channel-notifications/unsubscribe', { token: session.token, body: { endpoint } })
}

export function markConversationRead(
  session: Session,
  id: string,
): Promise<ApiResult<{ conversation: ChannelConversation }>> {
  return api<{ conversation: ChannelConversation }>(
    'POST',
    `/channel-conversations/${encodeURIComponent(id)}/read`,
    { token: session.token },
  )
}

/**
 * SSE 订阅：fetch 流带 Authorization 头，避免把令牌放进 query。
 * 回调收到单条会话变更；断开由调用方重连。
 */
export async function streamChannelConversations(
  session: Session,
  onConversation: (conversation: ChannelConversation) => void,
  signal: AbortSignal,
): Promise<void> {
  const send = (token: string) => fetch(`${BASE}/channel-conversations/stream`, {
    headers: { Authorization: `Bearer ${token}`, Accept: 'text/event-stream' },
    signal,
  })
  let response = await send(session.token)
  if (response.status === 401) {
    const renewed = await refreshAccessToken()
    if (!renewed) {
      notifyUnauthorizedOnce()
      throw new Error('channel stream HTTP 401')
    }
    response = await send(renewed)
    if (response.status === 401) {
      notifyUnauthorizedOnce()
      throw new Error('channel stream HTTP 401')
    }
  }
  if (!response.ok || !response.body) {
    throw new Error(`channel stream HTTP ${response.status}`)
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  while (true) {
    const { done, value } = await reader.read()
    if (done) return
    buffer += decoder.decode(value, { stream: true })
    let boundary = buffer.indexOf('\n\n')
    while (boundary >= 0) {
      const raw = buffer.slice(0, boundary)
      buffer = buffer.slice(boundary + 2)
      let event = 'message'
      const dataLines: string[] = []
      for (const line of raw.split('\n')) {
        if (line.startsWith('event:')) event = line.slice(6).trim()
        if (line.startsWith('data:')) dataLines.push(line.slice(5).trim())
      }
      if (event === 'conversation' && dataLines.length) {
        onConversation(JSON.parse(dataLines.join('\n')) as ChannelConversation)
      }
      boundary = buffer.indexOf('\n\n')
    }
  }
}

/**
 * 接管 / 释放回执（B10-A）：后端 `ChannelInboxController` 除 `conversation` 外还返回
 * `noticeSent`——只有飞书渠道真的推送成功才是 `true`；非飞书渠道与发送异常都是 `false`。
 * 旧部署没有这个字段，所以声明为可选，由调用方按「未提供 = 旧文案」处理。
 */
export function takeoverConversation(
  session: Session,
  id: string,
): Promise<ApiResult<TakeoverResult>> {
  return api<TakeoverResult>(
    'POST',
    `/channel-conversations/${encodeURIComponent(id)}/takeover`,
    { token: session.token },
  )
}

export function rejectCopilotDraft(
  session: Session,
  id: string,
  draftId: string,
  citationCount = 0,
): Promise<ApiResult<{ rejected: boolean; draftId: string; decision: string }>> {
  return api<{ rejected: boolean; draftId: string; decision: string }>(
    'POST',
    `/channel-conversations/${encodeURIComponent(id)}/reject-draft`,
    { token: session.token, body: { draftId, citationCount } },
  )
}

export function releaseConversation(
  session: Session,
  id: string,
): Promise<ApiResult<{ conversation: ChannelConversation; noticeSent?: boolean }>> {
  return api<{ conversation: ChannelConversation; noticeSent?: boolean }>(
    'POST',
    `/channel-conversations/${encodeURIComponent(id)}/release`,
    { token: session.token },
  )
}

export function replyConversation(
  session: Session,
  id: string,
  text: string,
  draft?: { draftId: string; draftText: string; citationCount: number },
): Promise<ApiResult<{ conversation: ChannelConversation }>> {
  return api<{ conversation: ChannelConversation }>(
    'POST',
    `/channel-conversations/${encodeURIComponent(id)}/reply`,
    {
      token: session.token,
      body: draft ? { text, ...draft } : { text },
    },
  )
}

// ── 会话记忆（AC-MEM-1）────────────────────────────────────────────────────

/** 摘要之外保留的结构化槽位；业务查询来源的槽位优先于买家自述。 */
export interface MemorySlot {
  value: string
  source: string
  trusted: boolean
}

export interface ConversationMemory {
  conversationId: string
  summary: string
  slots: Record<string, MemorySlot>
  status: string
  deleted: boolean
  updatedAt: string | null
}

export interface ConversationMemoryDeleteResult extends ConversationMemory {
  audit?: string
}

/** 坐席查看当前会话的摘要与槽位；买家令牌在服务端被拒绝。 */
export function getConversationMemory(
  session: Session,
  conversationId: string,
  customerId: string,
): Promise<ApiResult<ConversationMemory>> {
  const query = `?customerId=${encodeURIComponent(customerId)}`
  return api<ConversationMemory>(
    'GET',
    `/memory/${encodeURIComponent(conversationId)}${query}`,
    { token: session.token },
  )
}

/** 删除摘要与槽位，保留检查点并写入 summary.delete 审计。 */
export function deleteConversationMemory(
  session: Session,
  conversationId: string,
  customerId: string,
): Promise<ApiResult<ConversationMemoryDeleteResult>> {
  const query = `?customerId=${encodeURIComponent(customerId)}`
  return api<ConversationMemoryDeleteResult>(
    'DELETE',
    `/memory/${encodeURIComponent(conversationId)}${query}`,
    { token: session.token },
  )
}

// ── 知识飞轮（round44 票 190 / ADR 0078）─────────────────────────────────────
//
// 五个口都是 round43 票 186 在网关 `/api/v1/support/ops` 下开好的代理口，
// 本票只补前端调用——不新增后端面，也不在前端复制后端的准入判定。

/** ingest 待复核队列的一项（biz-mock `FeedbackService.FeedbackView`）。 */
export interface FeedbackItem {
  id: string
  verdict: string
  reason: string
  signals: string
  ruleIds: string
  ticketId: string | null
  /** 点踩开出的复核工单号（round46 票 194）；开单失败时为 null。 */
  reviewTicketId: string | null
  reviewStatus: string
  createdAt: string
}

/**
 * 知识修订的一行（biz-mock `KnowledgeRevisionService.RevisionView`）。
 *
 * <p>**没有 actor 字段**：视图契约不返回操作人。页面上只标得出「本次会话里由当前账号做的动作」，
 * 其余行的操作人只在审计日志里——这一点写进 Handoff 的未达成说明，不拿当前账号去冒充。
 */
export interface KnowledgeRevision {
  id: string
  tenantId: string
  feedbackId: string
  title: string
  body: string
  intent: string
  domain: string
  scope: string
  status: string
  createdAt: string
  publishedAt: string | null
  rejectedAt: string | null
  /**
   * B14-SP / ADR 0092：发布子状态，与 `status` 正交。
   * `PENDING` 编排中 / `EFFECTIVE` 已生效 / `FAILED` 失败可重试；V15 之前的历史行为 null。
   */
  publishState?: 'PENDING' | 'EFFECTIVE' | 'FAILED' | null
  /** 锁内算出的目标纪元；`EFFECTIVE` 时就是当前可见的 kb_epoch。 */
  publishTargetEpoch?: number | null
  /** 失败原因（含 rollback_pending 标记），只在 `FAILED` 时有值。 */
  publishError?: string | null
}

/** 发布/重试成功后的编排结果（网关 OpsController 直接回这一份）。 */
export interface PublishOutcome {
  id: string
  status: string
  publishState: 'EFFECTIVE'
  targetEpoch: number
  kbEpoch: number
}

/** 附稿请求体；字段名与 biz-mock `KnowledgeRevisionService.validateDraft` 逐项对齐。 */
export interface RevisionDraft {
  title: string
  body: string
  intent: string
  domain: string
  scope: string
}

/**
 * 复核队列。
 *
 * <p>不传 `status` 仍是 PENDING（老行为）。{@code REVIEWED} 用于刷新后恢复「已复核 · 可附稿」
 * ——round46 票 194 之前只有 PENDING 一个读口，刷新一次就再也附不了稿。
 */
export function feedbackReviewQueue(
  session: Session,
  status?: 'PENDING' | 'REVIEWED',
): Promise<ApiResult<FeedbackItem[]>> {
  const query = status ? `?status=${status}` : ''
  return api<FeedbackItem[]>('GET', `/feedback/review-queue${query}`, { token: session.token })
}

/** 复核完成（PENDING → REVIEWED）。请求体是空对象：动作本身没有参数。 */
export function reviewFeedback(id: string, session: Session): Promise<ApiResult<FeedbackItem>> {
  return api<FeedbackItem>('PATCH', `/feedback/${encodeURIComponent(id)}/review`, {
    token: session.token,
    body: {},
  })
}

export function fileRevision(
  feedbackId: string,
  draft: RevisionDraft,
  session: Session,
): Promise<ApiResult<KnowledgeRevision>> {
  return api<KnowledgeRevision>('POST', `/feedback/${encodeURIComponent(feedbackId)}/revision`, {
    token: session.token,
    body: draft,
  })
}

export function listKnowledgeRevisions(session: Session): Promise<ApiResult<KnowledgeRevision[]>> {
  return api<KnowledgeRevision[]>('GET', '/knowledge/revisions', { token: session.token })
}

// ── 批量 FAQ 上传（AC-KB-1）────────────────────────────────────────────────

export interface KnowledgeUploadEntry {
  id: string
  title: string
  body: string
  intent: string
  domain: string
  scope: string
  status: string
  publishState: string | null
  publishTargetEpoch: number | null
}

export interface KnowledgeUploadChunk {
  ruleId: string
  doc: string
  title: string
  headingPath: string
  text: string
}

export interface KnowledgeUploadBatch {
  batchId: string
  sourceName: string
  format: 'MD' | 'CSV'
  state: 'DRAFT' | 'PENDING' | 'EFFECTIVE' | 'FAILED' | 'ROLLING_BACK' | 'ROLLED_BACK'
  publishState: string | null
  entryCount: number
  chunkCount: number
  entries: KnowledgeUploadEntry[]
  chunks: KnowledgeUploadChunk[]
}

export interface KnowledgeUploadSummary {
  batchId: string
  sourceName: string
  format: 'MD' | 'CSV'
  state: KnowledgeUploadBatch['state']
  publishState: string | null
  publishTargetEpoch: number | null
  publishError: string | null
  entryCount: number
  createdAt: string
}

export interface KnowledgeUploadOutcome {
  batchId: string
  status: 'PUBLISHED' | 'REJECTED'
  state: 'EFFECTIVE' | 'ROLLED_BACK'
  publishState: 'EFFECTIVE' | 'ROLLED_BACK'
  targetEpoch: number
  kbEpoch: number
}

export interface KnowledgeUploadTrace {
  ruleId: string
  batchId: string
  sourceName: string
  entryId: string
  doc: string
  title: string
  intent: string
  domain: string
  scope: string
  headingPath: string
  publishTargetEpoch: number | null
  currentKbEpoch: number
}

export interface KnowledgeUploadRequest {
  file: File
  title: string
  intent: string
  domain: string
}

export function listKnowledgeUploads(session: Session): Promise<ApiResult<KnowledgeUploadSummary[]>> {
  return api<KnowledgeUploadSummary[]>('GET', '/knowledge/uploads', { token: session.token })
}

export function getKnowledgeUpload(batchId: string, session: Session): Promise<ApiResult<KnowledgeUploadBatch>> {
  return api<KnowledgeUploadBatch>('GET', `/knowledge/uploads/${encodeURIComponent(batchId)}`, {
    token: session.token,
  })
}

export function publishKnowledgeUpload(
  batchId: string,
  session: Session,
): Promise<ApiResult<KnowledgeUploadOutcome>> {
  return api<KnowledgeUploadOutcome>('POST', `/knowledge/uploads/${encodeURIComponent(batchId)}/publish`, {
    token: session.token,
  })
}

export function rollbackKnowledgeUpload(
  batchId: string,
  session: Session,
): Promise<ApiResult<KnowledgeUploadOutcome>> {
  return api<KnowledgeUploadOutcome>('POST', `/knowledge/uploads/${encodeURIComponent(batchId)}/rollback`, {
    token: session.token,
  })
}

export function traceKnowledgeUpload(
  ruleId: string,
  session: Session,
): Promise<ApiResult<KnowledgeUploadTrace>> {
  const query = new URLSearchParams({ ruleId }).toString()
  return api<KnowledgeUploadTrace>('GET', `/knowledge/uploads/trace?${query}`, { token: session.token })
}

/**
 * 上传原始文件字节。这里刻意保留原生 fetch：共享 request 固定写 JSON Content-Type，
 * 而本入口要原样送达非 UTF-8/CSV 引号证据，由网关做严格 UTF-8 与格式判定。
 */
export async function uploadKnowledgeFile(
  file: File,
  meta: { title?: string; intent?: string; domain?: string },
  session: Session,
): Promise<ApiResult<KnowledgeUploadBatch>> {
  const query = new URLSearchParams({ fileName: file.name })
  if (meta.title?.trim()) query.set('title', meta.title.trim())
  if (meta.intent?.trim()) query.set('intent', meta.intent.trim())
  if (meta.domain?.trim()) query.set('domain', meta.domain.trim())

  let response: Response
  try {
    response = await fetch(`${BASE}/knowledge/uploads?${query.toString()}`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${session.token}`,
        'Content-Type': 'application/octet-stream',
      },
      body: await file.arrayBuffer(),
    })
  } catch (unreachable) {
    const reason = unreachable instanceof Error ? unreachable.message : 'network error'
    return { status: 0, body: { message: `网关不可达（${reason}）` } }
  }
  if (response.status === 401) notifyUnauthorizedOnce()
  const text = await response.text()
  try {
    return { status: response.status, body: (text ? JSON.parse(text) : {}) as KnowledgeUploadBatch }
  } catch (badJson) {
    return { status: response.status, body: { message: text || '响应不是 JSON' } }
  }
}

export function publishRevision(id: string, session: Session): Promise<ApiResult<PublishOutcome>> {
  return api<PublishOutcome>('POST', `/knowledge/revisions/${encodeURIComponent(id)}/publish`, {
    token: session.token,
  })
}

/** B14-SP：FAILED 修订原 id 重试（与 publish 同一条持锁编排链）。 */
export function retryRevision(id: string, session: Session): Promise<ApiResult<PublishOutcome>> {
  return api<PublishOutcome>('POST', `/knowledge/revisions/${encodeURIComponent(id)}/retry`, {
    token: session.token,
  })
}

export function rejectRevision(id: string, session: Session): Promise<ApiResult<KnowledgeRevision>> {
  return api<KnowledgeRevision>('POST', `/knowledge/revisions/${encodeURIComponent(id)}/reject`, {
    token: session.token,
  })
}

/**
 * 知识动作的失败口径。
 *
 * <p>不复用 `describe()`：那一份的 404 是「这张单不存在」，409 是「单不在你手上」。
 * 同一串状态码在两条链路上是两件事，混用会把「修订已发布」读成「工单被别人领走」。
 * 400 时优先透出下游自己的 `error` 字段——biz-mock 的形状校验文案比前端猜的准。
 */
export function describeKnowledge(result: ApiResult<unknown>, done: string): string {
  if (result.status === 0) return messageOf(result.body) ?? '网关不可达'
  if (result.status === 401) return '登录已失效，请重新登录'
  if (result.status === 403) return messageOf(result.body) ?? '这个账号没有访问该功能的权限'
  if (result.status === 404) return '这条反馈或修订不存在，或不属于本店'
  if (result.status === 409) return '现在走不了这一步：状态不允许（未复核就附稿、或已发布再发布）'
  if (result.status === 400) return downstreamError(result.body) ?? '附稿字段不合法'
  if (result.status >= 200 && result.status < 300) return done
  return downstreamError(result.body) ?? `动作失败（HTTP ${result.status}）`
}

/** biz-mock 的形状错误体是 `{"error": "…"}`，网关逐字节透传；`messageOf` 只认 `message`。 */
function downstreamError(body: unknown): string | null {
  if (body && typeof body === 'object' && 'error' in body) {
    const text = (body as { error?: unknown }).error
    if (typeof text === 'string' && text) return text
  }
  return messageOf(body)
}

// ── 编排质量（ADR 0072 H4 / ADR 0073）───────────────────────────────────────

/** 通用指标行：标签字段随指标名变化，count 恒为次数。 */
export interface MetricRow {
  count: number
  [key: string]: string | number | boolean | null | undefined
}

export interface QualityReport {
  generatedAt: string
  scope: string
  requests: { total: number; fallbacks: number; fallbackRatio: number }
  handoff: {
    rows: MetricRow[]
    allowed: number
    blocked: number
    blockedRatio: number
    blockedByReason: Record<string, number>
    decisionSeconds: { count: number; meanSeconds: number; maxSeconds: number }
  }
  toolRisk: { rows: MetricRow[] }
  friction: {
    toolSuccessFallbacks: number
    repeatedSlotAsks: number
    repeatedSlotAsksByPhase: MetricRow[]
    handoffContextLosses: MetricRow[]
  }
  audit: {
    available: boolean
    source?: string
    windowMinutes?: number
    eventsScanned?: number
    actions: Record<string, number>
  }
}

/** 只读编排质量报表；坐席/管理员登录令牌即可读，不需要页面另填 ops token。 */
export function qualityReport(session: Session): Promise<ApiResult<QualityReport>> {
  return api<QualityReport>('GET', '/quality/report', { token: session.token })
}

// ── 运营视图（S-P1 / 票 246）──────────────────────────────────────────────

/** 退款运营审计事件：只含 REFUND_APPROVED / REFUND_REJECTED。 */
export interface RefundOperationsEvent {
  eventId: string
  action: string
  objectType?: string | null
  objectId: string
  refundId: string
  actor: string
  actorAuthenticated: boolean
  occurredAt: string
  detail?: string | null
}

/**
 * 主管运营只读聚合（票 246 契约 §3.3）。
 *
 * <p>`guardBlocks.today` 是**进程内**按本地日期分桶的拦截数，重启清零；
 * 页面必须按 `semantics` 渲染「今日（进程内，重启清零）」，不能写成今日全量。
 * `averageReviewSeconds` 是「提案 → 审核完成」的推导值，不是审核员操作耗时。
 */
export interface OperationsSummary {
  generatedAt: string
  windowDays: number
  windowStart: string
  pendingRefunds: number
  averageReviewSeconds: number | null
  guardBlocks: {
    today: number
    semantics: string
    processStartedAt: string
  }
  slaOverdueTickets: number
  refundFunnel: {
    proposed: number
    released: number
    rejected: number
    pending: number
  }
  reviewAudit: {
    reviewed: number
    complete: number
    missing: number
    missingRefundIds: string[]
  }
  recentRefundEvents: RefundOperationsEvent[]
}

/** 只读运营聚合；仅管理员令牌可读（后端拦截器与 controller 双重判定）。 */
export function operationsSummary(session: Session): Promise<ApiResult<OperationsSummary>> {
  return api<OperationsSummary>('GET', '/operations/summary?days=7', { token: session.token })
}

/** 审核退款。B3 起只允许坐席/管理员账号，且责任人必须是已验签账号。 */
export function reviewRefund(
  refundId: number,
  decision: 'APPROVE' | 'REJECT',
  note: string,
  session: Session,
): Promise<ApiResult<RefundReviewResult>> {
  return api<RefundReviewResult>('POST', `/refunds/${refundId}/review`, {
    token: session.token,
    body: { decision, note },
  })
}

/** B15-SP：员工列表 / 建坐席 / 重发邀请码 / 邀请码激活。 */
export function listStaff(session: Session): Promise<ApiResult<import('./types').StaffAccount[]>> {
  return request('/auth/accounts', { token: session.token })
}

export function createStaff(session: Session, username: string, displayName: string): Promise<ApiResult<import('./types').StaffAccount>> {
  return request('/auth/accounts', { method: 'POST', token: session.token, body: { username, displayName } })
}

export function reissueActivation(session: Session, accountId: string): Promise<ApiResult<import('./types').ActivationTicket>> {
  return request('/auth/accounts/' + encodeURIComponent(accountId) + '/activation', { token: session.token, method: 'POST' })
}

export function activateAccount(
  tenantId: string, username: string, code: string, newPassword: string,
): Promise<ApiResult<import('./types').StaffAccount>> {
  return request('/auth/activate', { method: 'POST', body: { tenantId, username, code, newPassword } })
}

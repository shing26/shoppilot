import {
  messageOf,
  notifyUnauthorizedOnce,
  refreshAccessToken,
  request,
  type ApiResult,
} from 'frontend-shared'
import { SseFrameReader } from './lib/sse'
import type { Citation, CitationDetail, Session, Ticket } from './types'

/**
 * 请求封装与失败出口在 `frontend-shared`（round36 / 票 151）：网络级失败（fetch reject）
 * 收进同一个出口，返回 `status: 0` 加一句为什么，不留下未捕获的 `Failed to fetch`。
 *
 * <p>本文件只保留买家自己的路径与失败文案：0 = 网关不可达；401 = 登录失效；
 * 403 = 没有这个买家数据的权限。这三个出口各有一句话，不混。
 */
export { messageOf }
export type { ApiResult }

/** 登录换令牌（round25 的 `/auth/login`，`AuthFilter` 对 `/auth/` 整体放行）。 */
export function login(tenantId: string, username: string, password: string): Promise<ApiResult<Session>> {
  return request<Session>('/auth/login', { method: 'POST', body: { tenantId, username, password } })
}

/**
 * 游客身份（round37）：本机演示一键开聊。
 *
 * <p>走回环调试口 `/auth/mock-token`（ADR 0014/0029）：它只在回环绑定上注册，
 * 非回环部署拿到 404 时页面回落为口令登录。顾客号固定 C001——演示段的默认买家。
 */
export async function guestSession(tenantId: string): Promise<ApiResult<Session>> {
  const result = await request<{ token: string; claims: { tid: string; cid: string }; expiresInSeconds: number }>(
    '/auth/mock-token',
    { method: 'POST', body: { tenantId, customerId: 'C001' } },
  )
  if (result.status !== 200) {
    return { status: result.status, body: result.body as { message?: string } }
  }
  const body = result.body as { token: string; claims: { tid: string; cid: string } }
  return {
    status: 200,
    body: {
      token: body.token,
      accountId: null,
      username: 'guest',
      role: 'BUYER',
      tenantId: body.claims.tid,
      customerId: body.claims.cid,
      displayName: '访客',
    },
  }
}

/**
 * 一键体验买家（UX-01）：服务端用演示口令换真买家令牌，浏览器不接触口令。
 *
 * <p>与坐席页共用 `/auth/demo-login`；容器演示档由 `SHOPPILOT_IDENTITY_DEMO_LOGIN_ENABLED=true`
 * 注册，默认关闭。非演示档返回 404 时页面回落为口令登录。
 */
export function demoBuyerLogin(tenantId: string): Promise<ApiResult<Session>> {
  return request<Session>('/auth/demo-login', { method: 'POST', body: { tenantId, role: 'buyer' } })
}

/** 当前店铺资料（round37）：店名、主营、本店承诺，只读且只认令牌里的租户。 */
export interface StoreProfile {
  tenantId: string
  name: string
  business: string
  guarantees: string
}

export function storeProfile(token: string): Promise<ApiResult<StoreProfile>> {
  return request<StoreProfile>('/api/v1/support/store-profile', { token })
}

/** 店铺清单：登录后把内部租户号换成店名（round36 / 票 151）。 */
export interface StoreInfo {
  tenantId: string
  name: string
  rateLimitQps?: number
}

/**
 * 店铺清单读面（网关 `/api/v1/support/ops/tenants` → biz-mock `/api/admin/tenants`）。
 *
 * <p>它在鉴权面内，所以只能**登录后**调用——这也是 B2 选 URL 店铺码而不是新增公开端点的原因
 * （ADR 0070）。取不到就继续显示店铺码，不编名字。
 */
export function stores(token: string): Promise<ApiResult<StoreInfo[]>> {
  return request<StoreInfo[]>('/api/v1/support/ops/tenants', { token })
}

/**
 * 我的工单（票 92）。
 *
 * <p>**不带任何买家号参数**：买家号只来自服务端按令牌过滤的结果。
 * 页面就算想传也没有可传的地方——那不是省事，是把 ADR 0005 防线一写成接口形状。
 */
export function myTickets(token: string): Promise<ApiResult<Ticket[]>> {
  return request<Ticket[]>('/api/v1/support/ops/tickets/mine', { token })
}

/** 买家自己的最近订单（ADR 0075）。同样不接受买家号参数，归属只在服务端判定。 */
export interface MyOrder {
  orderNo: string
  amountFen: number
  status: string
  categoryName: string
  serviceFlags: string[]
  createdAt: string
}

export function myOrders(token: string): Promise<ApiResult<MyOrder[]>> {
  return request<MyOrder[]>('/api/v1/support/orders/mine', { token })
}

/**
 * 订单详情与物流轨迹（round44 票 189）。
 *
 * <p>两条都是按订单号的子路径，归属仍在服务端判定：越权与不存在都回 404，页面拿到的
 * 是同一个出口，没法据此判断"这单存在但不是你的"。
 *
 * <p>`receiverPhone` 是**服务端脱敏后**的值（`138****5678`），前端不做二次处理——
 * 前端脱敏意味着明文已经过网。
 */
export interface OrderAddress {
  receiverName: string
  receiverPhone: string
  province: string
  city: string
  district: string
  detailAddress: string
}

export interface OrderDetail {
  orderNo: string
  amountFen: number
  status: string
  categoryName: string
  serviceFlags: string[]
  address: OrderAddress
  addressVersion: number
  createdAt: string
  paidAt: string | null
  shippedAt: string | null
  deliveredAt: string | null
  refundReview: string | null
  /** 到账边界：有退款时为 PAYMENT_CHANNEL，表示到账由支付渠道处理。 */
  payoutBoundary: string | null
}

export interface LogisticsNode {
  seq: number
  nodeCode: string
  description: string
  occurredAt: string
}

export interface OrderLogistics {
  orderNo: string
  cpCode: string | null
  cpName: string | null
  trackingNo: string | null
  /** 服务端已按发生时间倒序：第一条就是最新节点。 */
  nodes: LogisticsNode[]
}

export function orderDetail(token: string, orderNo: string): Promise<ApiResult<OrderDetail>> {
  return request<OrderDetail>('/api/v1/support/orders/mine/' + encodeURIComponent(orderNo), { token })
}

export function orderLogistics(token: string, orderNo: string): Promise<ApiResult<OrderLogistics>> {
  return request<OrderLogistics>(
    '/api/v1/support/orders/mine/' + encodeURIComponent(orderNo) + '/logistics',
    { token },
  )
}

/** 买家自己的单张工单详情（UX-03）：隔离由下游按令牌里的买家号再判一次。 */
export function myTicket(token: string, ticketId: string): Promise<ApiResult<Ticket>> {
  return request<Ticket>('/api/v1/support/ops/tickets/mine/' + encodeURIComponent(ticketId), { token })
}

/** 同步问答。SSE 那条在 `stream.ts` 里，因为它要逐帧处理。 */
export function ask(token: string, query: string, conversationId: string): Promise<ApiResult<{ answerId: string; answer: string; ticketId: string | null }>> {
  return request('/api/v1/support/chat', {
    method: 'POST',
    token,
    body: { query, idempotencyToken: `buyer-${conversationId}-${Date.now()}` },
  })
}

/**
 * 显式满意度回传（round45 票 191）。
 *
 * <p>这条口一直在（ADR 0039），但买家页从没有入口——README 写着「回复后可点踩/点赞」，
 * 产品里只有「重试」。补上它，round43 的知识飞轮才有真实起点。
 *
 * <p>`conversationId` 必须是**那次回答所在的会话**：网关按它取当次引用与工单，
 * 回填进 feedback 行。所以页面上会话 ID 记在消息对象上，而不是页面级的「当前会话」。
 * DOWN 会进人工复核队列（`reviewQueued`），UP 只计不审。
 */
export interface FeedbackAck {
  feedbackId: string | null
  reviewQueued: boolean
  ticketId: string | null
  ruleIds: string[]
}

export function answerFeedback(
  token: string,
  conversationId: string,
  verdict: 'UP' | 'DOWN',
  reason?: string,
): Promise<ApiResult<FeedbackAck>> {
  return request<FeedbackAck>('/api/v1/support/chat/feedback', {
    method: 'POST',
    token,
    body: { conversationId, verdict, reason: reason || undefined },
  })
}

/** Agent Run 的一条可见轨迹。只收面客可读的步骤，不透传内部 state detail。 */
export interface AgentRunStep {
  kind: 'plan' | 'state' | 'tool' | 'tool_result' | 'fallback'
  label: string
  status?: string
  /** 前端收到该步的时间，用于 Execution Card 的耗时汇总。 */
  at?: number
}

/**
 * 网关限流帧（`rate_limited`）的载荷。
 *
 * <p>限流不是 HTTP 错误：网关先发 `fallback(RATE_LIMITED)`，再发这一帧，然后直接收流，
 * **没有 `done`**。`retryAfterMs` 原样来自服务端，非法值在解析时归 0；
 * `message` 是服务端给的那句话，缺省为空串，由 `settleAnswer` 决定兜底文案。
 */
export interface RateLimitedFrame {
  retryAfterMs: number
  message: string
}

/** 编排中断帧（`status` + `state=ABORTED`）的载荷：`label` 是摘要，`detail` 是原因。 */
export interface AbortedFrame {
  label: string
  detail: string
}

/** SSE 流的响应体（`EventSource` 不支持 POST，所以逐帧手读，ADR 0006 的同款理由）。 */
/**
 * 逐帧读一条 SSE 回答。
 *
 * <p>`complete` 记录这条流是否真的收到过 `done`：README 的 SSE 契约把「没收到 `done`」
 * 定为客户端判定失败的唯一依据。流读完但没有 `done`（连接被上游提前收起、代理截断等）
 * 时 HTTP 仍是 200，`answerId/citations` 也都是空的——只看 HTTP 状态会把半截回答当成完成，
 * 所以把「收到过 done」原样交给调用方判定（`lib/chat.ts` 的 `settleAnswer`）。
 *
 * <p>`rateLimited` / `aborted` 把「为什么没收到 done」从帧里带出来：前者是限流
 * （服务端给了重试间隔与文案），后者是编排中断（`status.state=ABORTED` 的 label/detail）。
 * 没有对应帧时为 `null`，调用方据此在通用失败文案前先给出具体原因。
 */
export async function streamAnswer(
  token: string,
  query: string,
  conversationId: string,
  onToken: (chunk: string) => void,
  onTrace?: (step: AgentRunStep) => void,
  signal?: AbortSignal,
): Promise<ApiResult<{ answerId: string; ticketId: string | null; citations: Citation[]; citationDetails: CitationDetail[]; fallbackReason: string | null; complete: boolean; rateLimited: RateLimitedFrame | null; aborted: AbortedFrame | null }>> {
  const send = (accessToken: string) => fetch('/api/v1/support/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      Authorization: `Bearer ${accessToken.trim()}`,
      'X-Conversation-Id': conversationId,
    },
    body: JSON.stringify({ query, idempotencyToken: `buyer-${conversationId}-${Date.now()}` }),
    signal,
  })
  let res: Response
  try {
    res = await send(token)
    if (res.status === 401) {
      // 裸 fetch 也要走单飞刷新：SSE 在建立前收到 401，刷新后重发一次是安全的。
      const renewed = await refreshAccessToken()
      if (!renewed) {
        notifyUnauthorizedOnce()
        return { status: 401, body: { message: await res.text() } }
      }
      res = await send(renewed)
      if (res.status === 401) notifyUnauthorizedOnce()
    }
  } catch (unreachable) {
    if (signal?.aborted) {
      return { status: 499, body: { message: '已停止生成' } }
    }
    const reason = unreachable instanceof Error ? unreachable.message : 'network error'
    return { status: 0, body: { message: `网关不可达（${reason}）` } }
  }
  if (res.status / 100 !== 2) {
    return { status: res.status, body: { message: await res.text() } }
  }

  const reader = res.body?.getReader()
  if (!reader) {
    return { status: 0, body: { message: '这条浏览器不支持流式读取' } }
  }
  const decoder = new TextDecoder('utf-8')
  // 分帧下沉到 `lib/sse.ts`（round48 票 205）：边界规则与下沉前逐字一致，见该文件头。
  const frames = new SseFrameReader()
  let answer = ''
  let answerId = ''
  let ticketId: string | null = null
  let citations: Citation[] = []
  let citationDetails: CitationDetail[] = []
  let fallbackReason: string | null = null
  let rateLimited: RateLimitedFrame | null = null
  let aborted: AbortedFrame | null = null
  // README 的 SSE 契约：客户端判定失败的唯一依据是「没收到 done」。
  let sawDone = false

  try {
    for (;;) {
      const { done, value } = await reader.read()
      if (done) break
      for (const { event, data } of frames.push(decoder.decode(value, { stream: true }))) {
        if (event === 'token') {
          // token 帧的 data 是一段 JSON **字符串**（"片段"），不是对象——按 .text 取值会得到 undefined，
          // 拼出来是空串，于是「流式逐字」这条永远失败（round21 记过同一处）。
          const parsed = safeParse(data)
          const chunk = typeof parsed === 'string' ? parsed : ((parsed as Record<string, unknown>)?.text as string ?? '')
          if (chunk) {
            answer += chunk
            onToken(chunk)
          }
        } else if (event === 'plan') {
          const parsed = asObject(safeParse(data))
          const steps = Array.isArray(parsed.steps) ? parsed.steps.map(String) : []
          if (steps.length) onTrace?.({ kind: 'plan', label: `计划：${steps.join(' → ')}` })
        } else if (event === 'status') {
          const parsed = asObject(safeParse(data))
          const label = String(parsed.label ?? '')
          // 编排中断走同一条 status 帧，只是带 state=ABORTED：summary 仍进 trace，
          // 但失败原因要单独留给收尾文案，不再当普通状态文案重复一遍。
          if (parsed.state === 'ABORTED') {
            aborted = { label, detail: String(parsed.detail ?? '') }
          }
          if (label) onTrace?.({ kind: 'state', label })
        } else if (event === 'rate_limited') {
          const parsed = asObject(safeParse(data))
          const rawRetryAfter = parsed.retryAfterMs
          rateLimited = {
            // 非数字 / 非有限值 / 非正数一律归 0：调用方据此决定要不要说「约 N 秒后」。
            retryAfterMs:
              typeof rawRetryAfter === 'number' && Number.isFinite(rawRetryAfter) && rawRetryAfter > 0
                ? rawRetryAfter
                : 0,
            message: typeof parsed.message === 'string' ? parsed.message : '',
          }
        } else if (event === 'tool_executing') {
          const parsed = asObject(safeParse(data))
          const label = String(parsed.label ?? '')
          const tool = String(parsed.tool ?? '')
          onTrace?.({ kind: 'tool', label: label || `调用 ${tool || '业务系统'}` })
        } else if (event === 'tool_result') {
          const parsed = asObject(safeParse(data))
          const tool = String(parsed.tool ?? '')
          const status = String(parsed.status ?? '')
          onTrace?.({ kind: 'tool_result', label: `${tool || '业务系统'} 返回 ${status || '结果'}`, status })
        } else if (event === 'fallback') {
          const parsed = asObject(safeParse(data))
          fallbackReason = (parsed.reason as string) ?? fallbackReason
          ticketId = (parsed.ticketId as string) ?? ticketId
          onTrace?.({ kind: 'fallback', label: '转人工兜底', status: fallbackReason ?? undefined })
        } else if (event === 'done') {
          sawDone = true
          const parsed = asObject(safeParse(data))
          answerId = String(parsed.answerId ?? answerId)
          // round33 / ADR 0067：详情优先，citations 那份字符串契约照旧留着（旧客户端读它）
          citationDetails = (parsed.citationDetails as CitationDetail[]) ?? citationDetails
          citations = (parsed.citations as Citation[]) ?? citations
          ticketId = (parsed.ticketId as string) ?? ticketId
        }
      }
    }
  } catch (readFailure) {
    if (signal?.aborted) {
      return { status: 499, body: { message: '已停止生成' } }
    }
    return { status: 0, body: { message: '流式连接中断，请重试' } }
  }
  return {
    status: 200,
    body: { answerId, ticketId, citations, citationDetails, fallbackReason, complete: sawDone, rateLimited, aborted },
  }
}

function safeParse(raw: string): unknown {
  try {
    return JSON.parse(raw)
  } catch (unparsable) {
    return null
  }
}

/** 帧数据一律按对象读；它是字符串时（token 帧）返回空对象，调用点因此不必判两次类型。 */
function asObject(parsed: unknown): Record<string, unknown> {
  return parsed && typeof parsed === 'object' ? (parsed as Record<string, unknown>) : {}
}

/** 取下游那句话；页面各处直接展示，不要各自写一遍 if。 */
/** 三种失败各有各的说法，混成一句「加载失败」正是调试台修掉的那个毛病。 */
export function describe(result: ApiResult<unknown>, fallback: string): string {
  if (result.status === 0) return messageOf(result.body) ?? '网关不可达'
  if (result.status === 401) return '登录已失效，请重新登录'
  if (result.status === 403) return '这个账号没有查看买家数据的权限'
  if (result.status >= 200 && result.status < 300) return fallback
  return messageOf(result.body) ?? `请求失败（HTTP ${result.status}）`
}

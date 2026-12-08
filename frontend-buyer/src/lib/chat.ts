/**
 * 对话存档与一次回答的状态收尾（round48 票 205 / ADR 0083，从 `App.vue` 下沉）。
 *
 * <p>这两块是买家页最容易回归、又最不需要 DOM 的逻辑：存档要按店铺归属归一化，
 * 流式回答的 499 / 失败 / 成功三种收尾各自写不同文案与标记。把它们留在根组件里时，
 * 只能靠 Playwright 活体脚本事后验；下沉后 Vitest 可以直接喂输入断言输出。
 *
 * <p>**行为逐字照搬**：文案、标记与分支顺序都取自收口前的 `App.vue`，
 * 包括「刷新时还在流式中的回答按中断收尾」这条 round46 的约定。
 */
import type { CitationDetail } from '../types'
import type { ChatMessage, ServerAgentRun } from './format'
import { request, type ApiResult } from 'frontend-shared'

/** 存档上限：只留最近 100 条，避免长会话把 sessionStorage 配额吃满。 */
export const CHAT_LIMIT = 100

export interface StoredChat {
  conversation: string
  messages: ChatMessage[]
}

export interface RestoredChat {
  chat: StoredChat
  /** true = 存档不可用（坏 JSON / 换店 / 形状不对），调用方应删掉这个键。 */
  discard: boolean
}

const EMPTY: StoredChat = { conversation: '', messages: [] }

/**
 * 读回本标签页的对话。
 *
 * <p>存档跟着**店铺与买家**走（B9-A）：`tenantId` 与当前会话不一致就整份丢弃，换店不会
 * 看到上一家的对话；同店换账号同样丢弃——存档里的 `customerId` 与当前买家不同，或者
 * 根本没有 `customerId`（升级前的旧载荷）时，都不能拿来给下一位买家复用。
 * 当前未提供 `customerId`（未登录）时不做账号判定，与 base 的租户行为一致。
 *
 * <p>刷新时还在流式中的那条回答按「中断」收尾——页面已经重载，那条流再也回不来了，
 * 假装它还在等只会让界面永远转圈。
 */
export function restoreChat(raw: string | null, tenantId: string, customerId?: string): RestoredChat {
  if (!raw) return { chat: { ...EMPTY, messages: [] }, discard: false }
  try {
    const stored = JSON.parse(raw) as {
      tenantId?: string
      customerId?: string
      conversation?: string
      messages?: ChatMessage[]
    }
    if (!tenantId || stored.tenantId !== tenantId || !Array.isArray(stored.messages)) {
      return { chat: { ...EMPTY, messages: [] }, discard: true }
    }
    const currentCustomerId = (customerId ?? '').trim()
    const storedCustomerId = typeof stored.customerId === 'string' ? stored.customerId.trim() : ''
    if (currentCustomerId && storedCustomerId !== currentCustomerId) {
      return { chat: { ...EMPTY, messages: [] }, discard: true }
    }
    const messages = stored.messages.filter(
      (message) => message?.role === 'user' || message?.role === 'assistant',
    )
    for (const message of messages) {
      if (typeof message.text !== 'string') message.text = ''
      if (message.feedbackState === 'sending') message.feedbackState = undefined
      if (message.pending) {
        message.pending = false
        message.stopped = true
        if (!message.text.trim()) message.text = '刷新时中断了这次回答。'
        message.note = '刷新时中断，可以重试；问题已经留在上面。'
      }
    }
    return { chat: { conversation: stored.conversation ?? '', messages }, discard: false }
  } catch (unreadable) {
    return { chat: { ...EMPTY, messages: [] }, discard: true }
  }
}

/**
 * 写回本标签页的对话；调用方负责吞掉配额不足 / 隐私模式的异常。
 *
 * <p>`customerId` 以追加参数引入（B9-A）：不传时写空串，表示「这份存档没有买家身份」，
 * 下一位有身份的买家进入时会被 `restoreChat` 丢弃，不会串号。
 */
export function serializeChat(
  tenantId: string,
  conversation: string,
  messages: ChatMessage[],
  customerId?: string,
): string {
  return JSON.stringify({
    tenantId,
    customerId: customerId ?? '',
    conversation,
    messages: messages.slice(-CHAT_LIMIT),
  })
}

/** 一次流式回答开始前的重置。重试复用同一个消息对象，上一票作废。 */
export function beginAnswer(target: ChatMessage) {
  target.pending = true
  target.stopped = false
  target.failed = false
  target.note = undefined
  target.answerId = undefined
  target.citations = undefined
  target.text = ''
  target.trace = []
  target.feedback = undefined
  target.feedbackState = undefined
  target.feedbackError = undefined
}

export interface AnswerOutcome {
  status: number
  /** 非 200 时由调用方用 `describe()` 算好的展示文案。 */
  failureText?: string
  body?: {
    answerId?: string
    ticketId: string | null
    citationDetails?: CitationDetail[]
    fallbackReason: string | null
    /** 流里是否收到过 `done`；undefined（旧调用点/旧存档）按完整回答处理。 */
    complete?: boolean
    /** 服务端的 `rate_limited` 帧；没收到时为 null/undefined。 */
    rateLimited?: { retryAfterMs: number; message: string } | null
    /** 服务端的 `status.state=ABORTED` 帧；没收到时为 null/undefined。 */
    aborted?: { label: string; detail: string } | null
  }
}

/** 限流帧 message 为空时的兜底：只说事实，不编造工单。 */
const RATE_LIMITED_FALLBACK = '请求过于频繁，请稍后重试。'

/**
 * 一次回答的收尾。
 *
 * @return 需要刷新工单列表时返回工单号；其余情况返回 null（与「没有工单」不可混用：
 *         调用方只按它决定要不要再拉一次列表）
 */
export function settleAnswer(target: ChatMessage, outcome: AnswerOutcome): string | null {
  if (outcome.status === 499) {
    target.stopped = true
    if (!target.text.trim()) target.text = '已停止生成。'
    target.note = '已停止生成，可以重试；不用重新描述问题。'
    return null
  }
  if (outcome.status !== 200) {
    target.failed = true
    target.text = outcome.failureText ?? ''
    target.note = '这次没有连上，可以重试；问题已经留在上面。'
    return null
  }
  const body = outcome.body
  if (!body) return null
  // HTTP 200 不等于回答完整：README 的 SSE 契约把「没收到 done」定为客户端判定失败的唯一依据。
  // 上游提前收流时代理照样回 200，若在这里当成功，半截回答就永远停在「已完成」。
  if (body.complete === false) {
    target.failed = true
    // 没收到 done 的原因有先后：限流（服务端已给出重试间隔）> 编排中断 > 通用失败。
    // 三者都判失败，但不许把前两种落成「没有收到完整回答」。
    if (body.rateLimited) {
      const message = body.rateLimited.message.trim() || RATE_LIMITED_FALLBACK
      if (body.rateLimited.retryAfterMs > 0) {
        const seconds = Math.max(1, Math.ceil(body.rateLimited.retryAfterMs / 1000))
        target.text = `${message}（约 ${seconds} 秒后可重试）`
      } else {
        target.text = message
      }
      target.note = '请求过于频繁，可以稍后重试；问题已经留在上面。'
      return null
    }
    if (body.aborted) {
      const label = body.aborted.label.trim() || '本轮中断'
      const detail = body.aborted.detail.trim()
      target.text = detail ? `${label}：${detail}` : label
      target.note = '本轮中断，可以重试；问题已经留在上面。'
      return null
    }
    if (!target.text.trim()) {
      target.text = '这次没有收到完整回答，可以重试，或直接转人工。'
    }
    target.note = '这次没有收到完整回答，可以重试；问题已经留在上面。'
    return null
  }
  if (body.answerId) target.answerId = body.answerId
  target.citations = body.citationDetails ?? []
  if (!target.text.trim()) {
    target.text = '这次没有收到完整回答，可以重试，或直接转人工。'
  }
  if (body.fallbackReason) {
    const ticketInText = !!body.ticketId && target.text.includes(body.ticketId)
    target.note = body.ticketId
      ? (ticketInText
        ? '已转人工，进度在下方「我的工单」里，不用再重复描述。'
        : `已转人工：${body.ticketId}。进度在下方「我的工单」里，不用再重复描述。`)
      : '这次没能直接答出来，已转人工处理，不用再重复描述。'
  }
  return body.ticketId
}

/**
 * 按 answerId 回读服务端留档。失败只返回状态与一句话，由聊天流自己展示，
 * 不抛异常、不阻塞对话（SP-2）。
 */
export async function fetchAgentRun(token: string, answerId: string): Promise<ApiResult<ServerAgentRun>> {
  if (!token || !answerId) {
    return { status: 0, body: { message: '缺少登录态或回答编号' } }
  }
  return request<ServerAgentRun>('/api/v1/support/runs/' + encodeURIComponent(answerId), { token })
}

/**
 * 对话存档与回答收尾（round48 票 205 / ADR 0083）。
 *
 * <p>覆盖 round46/round47 定下来的三条现场约定：存档按店铺归属、刷新时在流式中的回答
 * 按中断收尾、一次回答的 499 / 失败 / 成功三种收尾文案互不串。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { streamAnswer } from '../api'
import {
  beginAnswer,
  CHAT_LIMIT,
  fetchAgentRun,
  restoreChat,
  serializeChat,
  settleAnswer,
  type AnswerOutcome,
} from './chat'
import type { ChatMessage, ServerAgentRun } from './format'

const stored = (overrides: Record<string, unknown> = {}) =>
  JSON.stringify({
    tenantId: 'T001',
    conversation: 'buyer-1',
    messages: [
      { role: 'user', text: '查订单' },
      { role: 'assistant', text: '好的', conversationId: 'buyer-1' },
    ],
    ...overrides,
  })

describe('restoreChat', () => {
  it('没有存档时返回空对话，且不要求删键', () => {
    expect(restoreChat(null, 'T001')).toEqual({
      chat: { conversation: '', messages: [] },
      discard: false,
    })
  })

  it('店铺不一致整份丢弃（换店不串对话）', () => {
    const restored = restoreChat(stored({ tenantId: 'T002' }), 'T001')
    expect(restored.discard).toBe(true)
    expect(restored.chat.messages).toEqual([])
  })

  it('没有店铺码时同样丢弃', () => {
    expect(restoreChat(stored(), '').discard).toBe(true)
  })

  it('坏 JSON 或消息不是数组时丢弃而不是抛', () => {
    expect(restoreChat('{oops', 'T001').discard).toBe(true)
    expect(restoreChat(stored({ messages: {} }), 'T001').discard).toBe(true)
  })

  it('只保留 user/assistant 两种角色', () => {
    const raw = stored({
      messages: [
        { role: 'user', text: 'a' },
        { role: 'system', text: '不该出现' },
        { role: 'assistant', text: 'b' },
      ],
    })
    expect(restoreChat(raw, 'T001').chat.messages.map((message) => message.text)).toEqual(['a', 'b'])
  })

  it('刷新时在流式中的回答按中断收尾，保住已经收到的文字', () => {
    const raw = stored({ messages: [{ role: 'assistant', text: '已经收到的半句', pending: true }] })
    const [message] = restoreChat(raw, 'T001').chat.messages
    expect(message).toMatchObject({ pending: false, stopped: true, text: '已经收到的半句' })
    expect(message.note).toBe('刷新时中断，可以重试；问题已经留在上面。')
  })

  it('流式中且一个字都没有时补一句中断说明', () => {
    const raw = stored({ messages: [{ role: 'assistant', text: '', pending: true }] })
    expect(restoreChat(raw, 'T001').chat.messages[0].text).toBe('刷新时中断了这次回答。')
  })

  it('未完成的反馈票退回未评状态', () => {
    const raw = stored({ messages: [{ role: 'assistant', text: '答', feedbackState: 'sending' }] })
    expect(restoreChat(raw, 'T001').chat.messages[0].feedbackState).toBeUndefined()
  })

  it('同租户不同买家整份丢弃（换账号不串对话）', () => {
    const restored = restoreChat(stored({ customerId: 'C002' }), 'T001', 'C001')
    expect(restored.discard).toBe(true)
    expect(restored.chat).toEqual({ conversation: '', messages: [] })
  })

  it('旧载荷没有 customerId 而当前买家有：同样丢弃', () => {
    const restored = restoreChat(stored(), 'T001', 'C001')
    expect(restored.discard).toBe(true)
    expect(restored.chat.messages).toEqual([])
  })

  it('同租户同买家恢复上一条对话', () => {
    const restored = restoreChat(stored({ customerId: 'C001' }), 'T001', 'C001')
    expect(restored.discard).toBe(false)
    expect(restored.chat.conversation).toBe('buyer-1')
    expect(restored.chat.messages).toHaveLength(2)
  })

  it('当前未提供买家号时不做账号判定（与按租户恢复一致）', () => {
    const restored = restoreChat(stored({ customerId: 'C002' }), 'T001')
    expect(restored.discard).toBe(false)
    expect(restored.chat.messages).toHaveLength(2)
  })
})

describe('serializeChat', () => {
  it('只留最近 CHAT_LIMIT 条，并带上店铺归属', () => {
    const messages: ChatMessage[] = Array.from({ length: CHAT_LIMIT + 5 }, (_, index) => ({
      role: 'user',
      text: `m${index}`,
    }))
    const parsed = JSON.parse(serializeChat('T001', 'buyer-9', messages))
    expect(parsed.tenantId).toBe('T001')
    expect(parsed.conversation).toBe('buyer-9')
    expect(parsed.messages).toHaveLength(CHAT_LIMIT)
    expect(parsed.messages[0].text).toBe('m5')
  })

  it('载荷带上当前买家号，恢复时据此判定是不是同一个人', () => {
    const parsed = JSON.parse(serializeChat('T001', 'buyer-9', [], 'C001'))
    expect(parsed.customerId).toBe('C001')
  })

  it('没传买家号时也写空串：明确标出这份存档没有身份，不能被下一位买家复用', () => {
    const parsed = JSON.parse(serializeChat('T001', 'buyer-9', []))
    expect(parsed.customerId).toBe('')
  })
})

describe('beginAnswer / settleAnswer', () => {
  it('开始新回答时清掉上一票与上一段流式状态', () => {
    const target: ChatMessage = {
      role: 'assistant',
      text: '旧答案',
      pending: false,
      stopped: true,
      failed: true,
      note: '旧的',
      feedback: 'DOWN',
      feedbackState: 'done',
      feedbackError: '旧的错',
      citations: [{ ruleId: 'R-1', heading: '标题', doc: 'x' }],
      trace: [{ kind: 'state', label: '旧步骤' }],
      answerId: 'old-trace',
    }
    beginAnswer(target)
    expect(target).toMatchObject({ pending: true, text: '', trace: [] })
    expect(target.stopped).toBe(false)
    expect(target.failed).toBe(false)
    expect(target.note).toBeUndefined()
    expect(target.citations).toBeUndefined()
    expect(target.feedback).toBeUndefined()
    expect(target.feedbackState).toBeUndefined()
    expect(target.feedbackError).toBeUndefined()
    expect(target.answerId).toBeUndefined()
  })

  it('499：标记已停止，空回答给一句兜底', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    expect(settleAnswer(target, { status: 499 })).toBeNull()
    expect(target.stopped).toBe(true)
    expect(target.text).toBe('已停止生成。')
    expect(target.note).toBe('已停止生成，可以重试；不用重新描述问题。')
  })

  it('499 时已经收到的半句保留', () => {
    const target: ChatMessage = { role: 'assistant', text: '已经生成的一半' }
    settleAnswer(target, { status: 499 })
    expect(target.text).toBe('已经生成的一半')
  })

  it('非 200：标记失败并展示调用方给的文案', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    expect(settleAnswer(target, { status: 0, failureText: '网关不可达' })).toBeNull()
    expect(target.failed).toBe(true)
    expect(target.text).toBe('网关不可达')
    expect(target.note).toBe('这次没有连上，可以重试；问题已经留在上面。')
  })

  it('200 且回答为空：给重试/转人工兜底', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, { status: 200, body: { ticketId: null, citationDetails: [], fallbackReason: null } })
    expect(target.text).toBe('这次没有收到完整回答，可以重试，或直接转人工。')
    expect(target.note).toBeUndefined()
  })

  it('200 + 降级：文案里已经有工单号时不重复贴', () => {
    const target: ChatMessage = { role: 'assistant', text: '已转人工：T-9，稍后处理' }
    const ticketId = settleAnswer(target, {
      status: 200,
      body: { ticketId: 'T-9', citationDetails: [], fallbackReason: 'TOOL_UNAVAILABLE' },
    })
    expect(ticketId).toBe('T-9')
    expect(target.note).toBe('已转人工，进度在下方「我的工单」里，不用再重复描述。')
  })

  it('200 + 降级：文案里没有工单号时贴出来', () => {
    const target: ChatMessage = { role: 'assistant', text: '这次答不了' }
    settleAnswer(target, {
      status: 200,
      body: { ticketId: 'T-9', citationDetails: [], fallbackReason: 'TOOL_UNAVAILABLE' },
    })
    expect(target.note).toBe('已转人工：T-9。进度在下方「我的工单」里，不用再重复描述。')
  })

  it('200 + 降级且没有工单：只说明转人工', () => {
    const target: ChatMessage = { role: 'assistant', text: '这次答不了' }
    settleAnswer(target, {
      status: 200,
      body: { ticketId: null, citationDetails: [], fallbackReason: 'BUDGET_EXCEEDED' },
    })
    expect(target.note).toBe('这次没能直接答出来，已转人工处理，不用再重复描述。')
  })

  it('200：引用详情写回消息对象', () => {
    const detail = { ruleId: 'R-1', heading: '七天无理由', doc: '退货政策' }
    const target: ChatMessage = { role: 'assistant', text: '答' }
    settleAnswer(target, {
      status: 200,
      body: { ticketId: null, citationDetails: [detail], fallbackReason: null },
    })
    expect(target.citations).toEqual([detail])
  })

  it('200：answerId 写回消息对象，供刷新后回读服务端轨迹', () => {
    const target: ChatMessage = { role: 'assistant', text: '答' }
    settleAnswer(target, {
      status: 200,
      body: { answerId: 'trace-123', ticketId: null, citationDetails: [], fallbackReason: null },
    })
    expect(target.answerId).toBe('trace-123')
  })
})

describe('截断的流（无 done）', () => {
  afterEach(() => vi.unstubAllGlobals())

  const settle = async (result: Awaited<ReturnType<typeof streamAnswer>>, target: ChatMessage) =>
    settleAnswer(target, {
      status: result.status,
      failureText: result.status === 200 ? undefined : '失败',
      body: result.body as AnswerOutcome['body'],
    })

  it('流读完但没有 done：判失败、保留半句、给出重试说明（旧实现当成功）', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(
      'event: token\ndata: "已经收到的一半"\n\n',
      { status: 200 },
    )))
    const target: ChatMessage = { role: 'assistant', text: '' }
    const result = await streamAnswer('token', '在吗', 'conv-1', (chunk) => { target.text += chunk })

    expect(result.status).toBe(200)
    expect((result.body as { complete: boolean }).complete).toBe(false)
    expect(await settle(result, target)).toBeNull()
    expect(target.failed).toBe(true)
    expect(target.stopped).not.toBe(true)
    expect(target.text).toBe('已经收到的一半')
    expect(target.note).toBe('这次没有收到完整回答，可以重试；问题已经留在上面。')
  })

  it('一个 token 都没收到的截断流：补上重试/转人工的兜底文案', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 200 })))
    const target: ChatMessage = { role: 'assistant', text: '' }
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined)

    await settle(result, target)
    expect(target.failed).toBe(true)
    expect(target.text).toBe('这次没有收到完整回答，可以重试，或直接转人工。')
  })

  it('收到 done 的正常回答不判失败', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(
      'event: token\ndata: "完整回答"\n\nevent: done\ndata: {"answerId":"a-1"}\n\n',
      { status: 200 },
    )))
    const target: ChatMessage = { role: 'assistant', text: '' }
    const result = await streamAnswer('token', '在吗', 'conv-1', (chunk) => { target.text += chunk })

    expect(result.status).toBe(200)
    expect((result.body as { complete: boolean }).complete).toBe(true)
    await settle(result, target)
    expect(target.failed).not.toBe(true)
    expect(target.stopped).not.toBe(true)
    expect(target.text).toBe('完整回答')
    expect(target.answerId).toBe('a-1')
    expect(target.note).toBeUndefined()
  })

  it('499 主动停止仍是已停止，不判失败', async () => {
    const controller = new AbortController()
    const encoder = new TextEncoder()
    vi.stubGlobal('fetch', vi.fn(async () => new Response(new ReadableStream({
      start(stream) {
        stream.enqueue(encoder.encode('event: token\ndata: "已经生成的一半"\n\n'))
        controller.abort()
      },
      pull(stream) {
        stream.error(new DOMException('aborted', 'AbortError'))
      },
    }), { status: 200 })))
    const target: ChatMessage = { role: 'assistant', text: '' }
    const result = await streamAnswer(
      'token', '在吗', 'conv-1', (chunk) => { target.text += chunk }, undefined, controller.signal,
    )

    expect(result.status).toBe(499)
    await settle(result, target)
    expect(target.stopped).toBe(true)
    expect(target.failed).not.toBe(true)
    expect(target.text).toBe('已经生成的一半')
  })
})

/**
 * 没收到 done 的两种「有原因」的收尾（B6-SP）：限流与编排中断。
 * 以前一律落「这次没有收到完整回答」，用户看不出是被限流还是这一轮被打断。
 */
describe('限流与中断的收尾文案', () => {
  afterEach(() => vi.unstubAllGlobals())

  const incomplete = {
    ticketId: null,
    citationDetails: [],
    fallbackReason: null,
    complete: false,
  }

  it('限流：用服务端 message，并按 retryAfterMs 向上取整附「约 N 秒后可重试」', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: {
        ...incomplete,
        rateLimited: { retryAfterMs: 1500, message: '当前咨询人数较多，请稍后再试。' },
      },
    })
    expect(target.failed).toBe(true)
    expect(target.text).toBe('当前咨询人数较多，请稍后再试。（约 2 秒后可重试）')
    expect(target.note).not.toBe('这次没有收到完整回答，可以重试；问题已经留在上面。')
  })

  it('限流：message 为空时给兜底文案，retryAfterMs 为 0 时不附秒数', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: { ...incomplete, rateLimited: { retryAfterMs: 0, message: '' } },
    })
    expect(target.failed).toBe(true)
    expect(target.text).toBe('请求过于频繁，请稍后重试。')
  })

  it('限流：不足 1 秒也按 1 秒说，不出现「约 0 秒」', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: { ...incomplete, rateLimited: { retryAfterMs: 1, message: '稍后再试。' } },
    })
    expect(target.text).toBe('稍后再试。（约 1 秒后可重试）')
  })

  it('中断：label + detail 落成具体原因，note 提示可重试', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: { ...incomplete, aborted: { label: '本轮中断', detail: '上游模型超时' } },
    })
    expect(target.failed).toBe(true)
    expect(target.text).toBe('本轮中断：上游模型超时')
    expect(target.note).toBe('本轮中断，可以重试；问题已经留在上面。')
  })

  it('中断：label 为空时用「本轮中断」，detail 为空时不附加冒号', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: { ...incomplete, aborted: { label: '', detail: '' } },
    })
    expect(target.text).toBe('本轮中断')
  })

  it('优先级：同时出现限流与中断时按限流文案收尾', () => {
    const target: ChatMessage = { role: 'assistant', text: '' }
    settleAnswer(target, {
      status: 200,
      body: {
        ...incomplete,
        rateLimited: { retryAfterMs: 3000, message: '当前咨询人数较多，请稍后再试。' },
        aborted: { label: '本轮中断', detail: '上游模型超时' },
      },
    })
    expect(target.text).toBe('当前咨询人数较多，请稍后再试。（约 3 秒后可重试）')
  })

  it('收到 done 时即使途中出现过 rate_limited 也不判失败', () => {
    const target: ChatMessage = { role: 'assistant', text: '完整回答' }
    const ticketId = settleAnswer(target, {
      status: 200,
      body: {
        answerId: 'a-1',
        ticketId: null,
        citationDetails: [],
        fallbackReason: null,
        complete: true,
        rateLimited: { retryAfterMs: 1500, message: '当前咨询人数较多，请稍后再试。' },
        aborted: null,
      },
    })
    expect(ticketId).toBeNull()
    expect(target.failed).not.toBe(true)
    expect(target.text).toBe('完整回答')
    expect(target.answerId).toBe('a-1')
    expect(target.note).toBeUndefined()
  })

  it('端到端：只有 rate_limited 的流收尾为限流文案，不再是通用失败', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(
      'event: fallback\ndata: {"reason":"RATE_LIMITED"}\n\n'
      + 'event: rate_limited\ndata: {"retryAfterMs":2000,"message":"当前咨询人数较多，请稍后再试。"}\n\n',
      { status: 200 },
    )))
    const target: ChatMessage = { role: 'assistant', text: '' }
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined)

    settleAnswer(target, { status: result.status, body: result.body as AnswerOutcome['body'] })
    expect(target.failed).toBe(true)
    expect(target.text).toBe('当前咨询人数较多，请稍后再试。（约 2 秒后可重试）')
    expect(target.text).not.toContain('没有收到完整回答')
  })
})

describe('fetchAgentRun', () => {
  afterEach(() => vi.unstubAllGlobals())

  it('按 answerId 拉取服务端留档，并带上登录令牌', async () => {
    const fetchMock = vi.fn(async (url: string, init?: RequestInit) => {
      expect(url).toBe('/api/v1/support/runs/run-1')
      expect(init?.headers).toMatchObject({ Authorization: 'Bearer token' })
      return new Response(JSON.stringify({
        answerId: 'run-1',
        trace: [{ state: 'REPLY', elapsedMillis: 9 }],
      }), { status: 200 })
    })
    vi.stubGlobal('fetch', fetchMock)

    const result = await fetchAgentRun('token', 'run-1')

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(result.status).toBe(200)
    expect((result.body as ServerAgentRun).trace?.[0].state).toBe('REPLY')
  })

  it('404 与网关不可达都不抛出，交给聊天流显示一句提示', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response('', { status: 404 })))
    expect((await fetchAgentRun('token', 'run-gone')).status).toBe(404)

    vi.stubGlobal('fetch', vi.fn(async () => {
      throw new Error('offline')
    }))
    const unreachable = await fetchAgentRun('token', 'run-offline')
    expect(unreachable.status).toBe(0)
    expect(unreachable.body).toMatchObject({ message: expect.stringContaining('网关不可达') })
  })
})

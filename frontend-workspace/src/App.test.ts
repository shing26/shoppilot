/**
 * 工单队列自动刷新（B8-A）的行为测试。
 *
 * <p>本仓的 0-token 门禁刻意不带 `@vue/test-utils` / jsdom；Vitest 在 node 环境把 SFC
 * 编译成 SSR 形态（只有 `ssrRender`，没有客户端 `render`），所以这里**不渲染整棵组件树**：
 * 给根组件补一个空 `render`，让 `setup` / `onMounted` / 定时器照常运行，再从组件实例的
 * `setupState` 断言队列与选中单的真实状态。徽标与侧栏文案用 `renderToString` 单独核对，
 * 因为它们是纯展示的 SFC，SSR 能如实渲染。
 *
 * <p>覆盖契约 AC7 的 a–d：
 * a) 一个周期后自动刷新并更新列表与徽标；
 * b) 隐藏时暂停、恢复可见立即刷新并恢复定时器；
 * c) 轮询失败保留旧列表与选中单，只留非阻塞提示；
 * d) 登出后停止轮询。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createRenderer, createSSRApp, nextTick, type RendererOptions } from 'vue'
import { renderToString } from 'vue/server-renderer'

vi.mock('./api', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./api')>()
  return {
    ...actual,
    listTickets: vi.fn(),
    takeoverConversation: vi.fn(),
    releaseConversation: vi.fn(),
    listChannelConversations: vi.fn(),
    streamChannelConversations: vi.fn(),
    publishRevision: vi.fn(),
    rejectRevision: vi.fn(),
    retryRevision: vi.fn(),
  }
})

import App from './App.vue'
import SideNav from './components/SideNav.vue'
import {
  listChannelConversations,
  listTickets,
  publishRevision,
  rejectRevision,
  retryRevision,
  releaseConversation,
  streamChannelConversations,
  takeoverConversation,
  type ChannelConversation,
  type KnowledgeRevision,
} from './api'
import type { Ticket } from './types'

// ── 最小宿主树：只让 Vue 有一个可挂载的容器，渲染结果不参与断言 ──────────────
interface HostNode {
  props: Record<string, unknown>
  children: HostNode[]
  parent: HostNode | null
}

function hostNode(): HostNode {
  return { props: {}, children: [], parent: null }
}

const nodeOps: RendererOptions<HostNode, HostNode> = {
  patchProp(el, key, _prev, next) {
    el.props[key] = next
  },
  insert(el, parent) {
    el.parent = parent
    parent.children.push(el)
  },
  remove(el) {
    el.parent = null
  },
  createElement() {
    return hostNode()
  },
  createText() {
    return hostNode()
  },
  createComment() {
    return hostNode()
  },
  setText() {},
  setElementText() {},
  parentNode(node) {
    return node.parent
  },
  nextSibling() {
    return null
  },
}

const renderer = createRenderer<HostNode, HostNode>(nodeOps)

// ── 浏览器环境替身：App.vue 在 setup/onMounted 里读这些全局 ────────────────
class MemoryStorage {
  private store = new Map<string, string>()

  getItem(key: string): string | null {
    return this.store.get(key) ?? null
  }

  setItem(key: string, value: string): void {
    this.store.set(key, value)
  }

  removeItem(key: string): void {
    this.store.delete(key)
  }
}

interface FakeDocument {
  hidden: boolean
  visibilityState: 'visible' | 'hidden'
  addEventListener(type: string, handler: () => void): void
  removeEventListener(type: string, handler: () => void): void
  dispatch(type: string): void
}

function createFakeDocument(): FakeDocument {
  const listeners = new Map<string, Set<() => void>>()
  return {
    hidden: false,
    visibilityState: 'visible',
    addEventListener(type, handler) {
      const set = listeners.get(type) ?? new Set<() => void>()
      set.add(handler)
      listeners.set(type, set)
    },
    removeEventListener(type, handler) {
      listeners.get(type)?.delete(handler)
    },
    dispatch(type) {
      for (const handler of [...(listeners.get(type) ?? [])]) handler()
    },
  }
}

const SESSION = {
  token: 'test-token',
  accountId: 'acc-1',
  username: 'agent',
  role: 'AGENT',
  tenantId: 'T001',
  customerId: null,
  displayName: '坐席甲',
  capabilities: ['tickets'],
}

const globals = globalThis as Record<string, unknown>
const ORIGINAL = {
  window: globals.window,
  document: globals.document,
  location: globals.location,
  localStorage: globals.localStorage,
  sessionStorage: globals.sessionStorage,
  fetch: globals.fetch,
}

function setGlobal(key: keyof typeof ORIGINAL, value: unknown): void {
  Object.defineProperty(globalThis, key, { value, configurable: true, writable: true })
}

function restoreGlobal(key: keyof typeof ORIGINAL): void {
  if (ORIGINAL[key] === undefined) {
    delete globals[key]
    return
  }
  setGlobal(key, ORIGINAL[key])
}

const listTicketsMock = vi.mocked(listTickets)
const takeoverMock = vi.mocked(takeoverConversation)
const releaseMock = vi.mocked(releaseConversation)
const listConversationsMock = vi.mocked(listChannelConversations)
const streamMock = vi.mocked(streamChannelConversations)
const publishMock = vi.mocked(publishRevision)
const rejectMock = vi.mocked(rejectRevision)
const retryMock = vi.mocked(retryRevision)

function ticket(overrides: Partial<Ticket> = {}): Ticket {
  return {
    id: 'T1700000000000-1',
    tenantId: 'T001',
    customerId: 'C001',
    reason: 'REFUND',
    userQuery: '申请退款，订单一直没发货',
    status: 'OPEN',
    priority: 'normal',
    createdAt: '2026-09-01T10:00:00Z',
    source: 'DEGRADE',
    queue: 'DEFAULT',
    assignee: null,
    slaDeadline: null,
    escalatedAt: null,
    transcript: '',
    payload: null,
    ...overrides,
  }
}

const FIRST = ticket({ id: 'T1700000000000-1', userQuery: '第一张单：退款', createdAt: '2026-09-02T10:00:00Z' })
const SECOND = ticket({
  id: 'T1700000000000-2',
  userQuery: '第二张单：改地址',
  createdAt: '2026-09-01T10:00:00Z',
})

function conversation(overrides: Partial<ChannelConversation> = {}): ChannelConversation {
  return {
    conversationId: 'feishu:chat-1',
    channel: 'feishu',
    tenantId: 'T001',
    customerId: 'C001',
    status: 'BOT',
    assignee: null,
    unread: 0,
    messages: [],
    lastMessage: '你好',
    lastAt: '2026-09-02T10:00:00Z',
    handoffTicketId: null,
    ...overrides,
  }
}

interface AppState {
  tickets: Ticket[]
  selectedId: string
  loadError: string
  loading: boolean
  notices: { id: string; tone: string; message: string }[]
  session: { capabilities: string[] } | null
  signOut: () => void
  conversations: ChannelConversation[]
  selectedConversationId: string
  conversationNote: string
  conversationError: string
  runConversation: (action: 'takeover' | 'release') => Promise<void>
  // B13：反馈定位、SSE 补拉、修订二次确认。
  view: string
  locateFeedbackId: string
  locateSeq: number
  openFeedbackReview: (feedbackId: string) => void
  startConversationStream: () => void
  stopConversationStream: () => void
  revisionAction: { kind: 'publish' | 'reject'; revisionId: string } | null
  revisionActionError: string
  requestRevisionAction: (kind: 'publish' | 'reject', revisionId: string) => void
  closeRevisionAction: () => void
  confirmRevisionAction: () => Promise<void>
  retryKnowledgeRevision: (revisionId: string) => Promise<boolean>
}

let app: ReturnType<typeof renderer.createApp> | null = null
let fakeDocument: FakeDocument

function mountApp(): void {
  // SSR 形态的 SFC 没有客户端 render；补一个空 render 只为让生命周期与响应式状态活起来。
  ;(App as unknown as { render: () => null }).render = () => null
  app = renderer.createApp(App)
  app.provide(Symbol.for('v-scx'), { modules: new Set<string>() })
  app.mount(hostNode())
}

function state(): AppState {
  const instance = (app as unknown as { _instance?: { setupState: AppState } })._instance
  if (!instance) throw new Error('App 尚未挂载')
  return instance.setupState
}

async function settle(): Promise<void> {
  await nextTick()
  for (let i = 0; i < 8; i += 1) await Promise.resolve()
  await nextTick()
}

/** 侧栏是纯展示组件：用 SSR 核对「列表长度 → 徽标」「周期 → 文案」。 */
async function renderSideNav(ticketCount: number, refreshSeconds = 40): Promise<string> {
  return renderToString(createSSRApp(SideNav, {
    view: 'queue',
    ticketCount,
    unread: 0,
    refundCount: 0,
    knowledgeCount: 0,
    tenantId: 'T001',
    capabilities: ['tickets'],
    role: 'AGENT',
    refreshSeconds,
  }))
}

function badgeOf(html: string): string {
  return /<em[^>]*>(\d+)<\/em>/.exec(html)?.[1] ?? ''
}

beforeEach(() => {
  vi.useFakeTimers()
  fakeDocument = createFakeDocument()
  const sessionStorage = new MemoryStorage()
  sessionStorage.setItem('shoppilot.session', JSON.stringify(SESSION))
  setGlobal('window', globalThis)
  setGlobal('document', fakeDocument)
  setGlobal('location', { search: '' })
  setGlobal('localStorage', new MemoryStorage())
  setGlobal('sessionStorage', sessionStorage)
  // 登出等身份请求不应触网：所有请求都回一个空 204。
  setGlobal('fetch', vi.fn(async () => ({ status: 204, ok: true, text: async () => '' })))
  listTicketsMock.mockReset()
  takeoverMock.mockReset()
  releaseMock.mockReset()
  listConversationsMock.mockReset()
  streamMock.mockReset()
  publishMock.mockReset()
  rejectMock.mockReset()
  retryMock.mockReset()
  listConversationsMock.mockResolvedValue({ status: 200, body: { conversations: [] } })
})

afterEach(() => {
  app?.unmount()
  app = null
  vi.useRealTimers()
  restoreGlobal('window')
  restoreGlobal('document')
  restoreGlobal('location')
  restoreGlobal('localStorage')
  restoreGlobal('sessionStorage')
  restoreGlobal('fetch')
})

describe('工单队列自动刷新（B8-A）', () => {
  it('a) 一个周期后自动刷新，列表与侧栏徽标一起更新', async () => {
    listTicketsMock
      .mockResolvedValueOnce({ status: 200, body: [FIRST] })
      .mockResolvedValueOnce({ status: 200, body: [FIRST, SECOND] })

    mountApp()
    await settle()

    expect(listTicketsMock).toHaveBeenCalledTimes(1)
    expect(state().tickets.map((row) => row.id)).toEqual([FIRST.id])
    expect(badgeOf(await renderSideNav(state().tickets.length))).toBe('1')
    // 文案与轮询周期同源：40s 落在契约的 30–60s 内，也不再写「SLA 自动刷新」。
    const nav = await renderSideNav(1)
    expect(nav).toContain('队列每 40 秒自动刷新')
    expect(nav).not.toContain('SLA 自动刷新')

    await vi.advanceTimersByTimeAsync(40_000)
    await settle()

    expect(listTicketsMock).toHaveBeenCalledTimes(2)
    expect(state().tickets.map((row) => row.id)).toEqual([FIRST.id, SECOND.id])
    // 徽标取自同一个 tickets 长度（App 把它作为 `ticket-count` 传给侧栏）。
    expect(badgeOf(await renderSideNav(state().tickets.length))).toBe('2')
  })

  it('b) 隐藏时暂停轮询，恢复可见立即刷新一次并恢复定时器', async () => {
    listTicketsMock
      .mockResolvedValueOnce({ status: 200, body: [FIRST] })
      .mockResolvedValueOnce({ status: 200, body: [FIRST, SECOND] })
      .mockResolvedValue({ status: 200, body: [FIRST] })

    mountApp()
    await settle()
    expect(listTicketsMock).toHaveBeenCalledTimes(1)

    fakeDocument.hidden = true
    fakeDocument.visibilityState = 'hidden'
    fakeDocument.dispatch('visibilitychange')
    await vi.advanceTimersByTimeAsync(120_000)
    await settle()
    // 隐藏期间一个周期都不该发出。
    expect(listTicketsMock).toHaveBeenCalledTimes(1)

    fakeDocument.hidden = false
    fakeDocument.visibilityState = 'visible'
    fakeDocument.dispatch('visibilitychange')
    await settle()
    // 回来立刻补一次，而不是等下一个 40s。
    expect(listTicketsMock).toHaveBeenCalledTimes(2)
    expect(state().tickets.map((row) => row.id)).toEqual([FIRST.id, SECOND.id])

    await vi.advanceTimersByTimeAsync(40_000)
    await settle()
    // 定时器已经恢复。
    expect(listTicketsMock).toHaveBeenCalledTimes(3)
  })

  it('b2) 上一拍还在途时不叠加新请求', async () => {
    let resolvePending: ((value: Awaited<ReturnType<typeof listTickets>>) => void) | null = null
    listTicketsMock
      .mockResolvedValueOnce({ status: 200, body: [FIRST] })
      .mockImplementationOnce(() => new Promise((resolve) => {
        resolvePending = resolve
      }))

    mountApp()
    await settle()
    expect(listTicketsMock).toHaveBeenCalledTimes(1)

    await vi.advanceTimersByTimeAsync(40_000)
    expect(listTicketsMock).toHaveBeenCalledTimes(2)

    // 第二拍在途，再推进一个周期仍然只有两个请求。
    await vi.advanceTimersByTimeAsync(40_000)
    expect(listTicketsMock).toHaveBeenCalledTimes(2)

    resolvePending!({ status: 200, body: [FIRST] })
    await settle()
  })

  it('c) 轮询失败保留旧列表与选中单，只留非阻塞提示', async () => {
    listTicketsMock
      .mockResolvedValueOnce({ status: 200, body: [FIRST, SECOND] })
      .mockResolvedValueOnce({ status: 0, body: { message: '网关不可达' } })

    mountApp()
    await settle()

    expect(state().tickets.map((row) => row.id)).toEqual([FIRST.id, SECOND.id])
    expect(state().selectedId).toBe(FIRST.id)

    await vi.advanceTimersByTimeAsync(40_000)
    await settle()

    // 旧列表没被清空，也不是「空队列」。
    expect(state().tickets.map((row) => row.id)).toEqual([FIRST.id, SECOND.id])
    // 选中单仍然是第一张。
    expect(state().selectedId).toBe(FIRST.id)
    // 失败只以非阻塞提示出现（统一反馈层），不占满页面。
    expect(state().loadError).toContain('网关不可达')
    expect(state().notices).toContainEqual(
      expect.objectContaining({ id: 'queue:load', tone: 'error' }),
    )
    expect(state().notices.find((notice) => notice.id === 'queue:load')?.message).toContain('网关不可达')
  })

  it('d) 登出后停止轮询', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [FIRST] })

    mountApp()
    await settle()
    expect(listTicketsMock).toHaveBeenCalledTimes(1)

    // 先证明轮询确实在跑，再登出。
    await vi.advanceTimersByTimeAsync(40_000)
    await settle()
    expect(listTicketsMock).toHaveBeenCalledTimes(2)

    state().signOut()
    await settle()
    expect(state().session).toBeNull()

    await vi.advanceTimersByTimeAsync(120_000)
    await settle()
    expect(listTicketsMock).toHaveBeenCalledTimes(2)
  })
})

describe('接管/释放回执如实反映通知是否送达（B10-A）', () => {
  /** 挂载后选中一条渠道会话，再按指定动作跑一次回执。 */
  async function runHandoff(
    target: ChannelConversation,
    action: 'takeover' | 'release',
  ): Promise<void> {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    mountApp()
    await settle()
    state().conversations = [target]
    state().selectedConversationId = target.conversationId
    await state().runConversation(action)
    await settle()
  }

  it('a) feishu + noticeSent:false 的接管 → 回执含「未收到」', async () => {
    const target = conversation({ channel: 'feishu' })
    takeoverMock.mockResolvedValue({
      status: 200,
      body: { conversation: target, noticeSent: false },
    })

    await runHandoff(target, 'takeover')

    expect(state().conversationNote).toContain('未收到')
    expect(state().conversationNote).toContain('已接管')
  })

  it('b) feishu + noticeSent:true → 逐字「已接管会话」', async () => {
    const target = conversation({ channel: 'feishu' })
    takeoverMock.mockResolvedValue({
      status: 200,
      body: { conversation: target, noticeSent: true },
    })

    await runHandoff(target, 'takeover')

    expect(state().conversationNote).toBe('已接管会话')
  })

  it('c) web + noticeSent:false → 逐字「已接管会话」，不警告', async () => {
    const target = conversation({ conversationId: 'web:visitor-1', channel: 'web' })
    takeoverMock.mockResolvedValue({
      status: 200,
      body: { conversation: target, noticeSent: false },
    })

    await runHandoff(target, 'takeover')

    expect(state().conversationNote).toBe('已接管会话')
    expect(state().conversationNote).not.toContain('未收到')
  })

  it('d) 非 2xx → conversationError 非空、conversationNote 为空', async () => {
    const target = conversation({ channel: 'feishu' })
    releaseMock.mockResolvedValue({ status: 409, body: { message: '这张会话未由你接管' } })

    await runHandoff(target, 'release')

    expect(state().conversationError).not.toBe('')
    expect(state().conversationNote).toBe('')
  })
})

function revision(overrides: Partial<KnowledgeRevision> = {}): KnowledgeRevision {
  return {
    id: 'rev-1',
    tenantId: 'T001',
    feedbackId: 'fb-1',
    title: '七天无理由退货的适用范围',
    body: '正文',
    intent: 'POLICY_RETURN',
    domain: 'ECOMMERCE',
    scope: 'SHOP',
    status: 'PUBLISHED',
    createdAt: '2026-09-01T10:00:00Z',
    publishedAt: '2026-09-02T10:00:00Z',
    rejectedAt: null,
    ...overrides,
  }
}

describe('工单跳知识视图定位反馈（B13）', () => {
  it('openFeedbackReview 写入定位 id 并递增 seq，可对同一 id 重复触发', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    mountApp()
    await settle()

    state().openFeedbackReview('fb-9')
    await settle()

    expect(state().locateFeedbackId).toBe('fb-9')
    expect(state().locateSeq).toBe(1)
    expect(state().view).toBe('knowledge')

    state().openFeedbackReview('fb-9')
    await settle()

    // 同一个反馈再点一次也要重新定位：源值靠 locateSeq 变化。
    expect(state().locateFeedbackId).toBe('fb-9')
    expect(state().locateSeq).toBe(2)
  })
})

describe('渠道 SSE 断线补拉会话列表（B13）', () => {
  it('流自然结束后补拉一次；显式 stop 不补拉', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    mountApp()
    await settle()

    state().session = { capabilities: ['conversations'] }

    let endStream: (() => void) | null = null
    streamMock.mockImplementationOnce(() => new Promise<void>((resolve) => {
      endStream = resolve
    }))

    state().startConversationStream()
    await settle()
    expect(streamMock).toHaveBeenCalledTimes(1)
    // 流还开着，断线补拉尚未发生（挂载时也没有发起过列表请求）。
    expect(listConversationsMock).not.toHaveBeenCalled()

    endStream!()
    await settle()
    await settle()

    expect(listConversationsMock).toHaveBeenCalledTimes(1)

    // 第二次启动后显式 stop：流被 abort，finally 走提前返回，不补拉。
    streamMock.mockImplementationOnce((_session, _onConversation, signal) => new Promise<void>((resolve) => {
      signal.addEventListener('abort', () => resolve())
    }))
    state().startConversationStream()
    await settle()
    state().stopConversationStream()
    await settle()
    await settle()

    expect(listConversationsMock).toHaveBeenCalledTimes(1)
  })
})

describe('修订发布/驳回先二次确认（B13）', () => {
  it('a) 发布：开框不调 API，确认后调用一次并关框', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    publishMock.mockResolvedValue({
      status: 200,
      body: { id: 'rev-1', status: 'PUBLISHED', publishState: 'EFFECTIVE', targetEpoch: 5, kbEpoch: 5 },
    })
    mountApp()
    await settle()

    state().requestRevisionAction('publish', 'rev-1')
    await settle()

    expect(publishMock).not.toHaveBeenCalled()
    expect(state().revisionAction).toEqual({ kind: 'publish', revisionId: 'rev-1' })

    await state().confirmRevisionAction()
    await settle()

    expect(publishMock).toHaveBeenCalledTimes(1)
    expect(publishMock.mock.calls[0][0]).toBe('rev-1')
    expect(state().revisionAction).toBeNull()
    expect(state().revisionActionError).toBe('')
  })

  it('b) 发布失败：框保持打开且框内错误非空', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    publishMock.mockResolvedValue({ status: 409, body: { message: '已发布' } })
    mountApp()
    await settle()

    state().requestRevisionAction('publish', 'rev-1')
    await state().confirmRevisionAction()
    await settle()

    expect(publishMock).toHaveBeenCalledTimes(1)
    expect(state().revisionAction).toEqual({ kind: 'publish', revisionId: 'rev-1' })
    expect(state().revisionActionError).not.toBe('')
  })

  it('c) 驳回：同样先开框，确认后调用一次并关框', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    rejectMock.mockResolvedValue({ status: 200, body: revision({ id: 'rev-2', status: 'REJECTED', publishedAt: null, rejectedAt: '2026-09-03T10:00:00Z' }) })
    mountApp()
    await settle()

    state().requestRevisionAction('reject', 'rev-2')
    await settle()
    expect(rejectMock).not.toHaveBeenCalled()
    expect(state().revisionAction).toEqual({ kind: 'reject', revisionId: 'rev-2' })

    await state().confirmRevisionAction()
    await settle()

    expect(rejectMock).toHaveBeenCalledTimes(1)
    expect(rejectMock.mock.calls[0][0]).toBe('rev-2')
    expect(state().revisionAction).toBeNull()
  })

  it('d) 驳回失败：框保持打开且框内错误非空', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    rejectMock.mockResolvedValue({ status: 409, body: { message: '已驳回' } })
    mountApp()
    await settle()

    state().requestRevisionAction('reject', 'rev-2')
    await state().confirmRevisionAction()
    await settle()

    expect(rejectMock).toHaveBeenCalledTimes(1)
    expect(state().revisionAction).toEqual({ kind: 'reject', revisionId: 'rev-2' })
    expect(state().revisionActionError).not.toBe('')
  })

  it('f) FAILED 重试：直接调用一次 API，不经过确认框', async () => {
    listTicketsMock.mockResolvedValue({ status: 200, body: [] })
    retryMock.mockResolvedValue({
      status: 200,
      body: { id: 'rev-1', status: 'PUBLISHED', publishState: 'EFFECTIVE', targetEpoch: 7, kbEpoch: 7 },
    })
    mountApp()
    await settle()

    const ok = await state().retryKnowledgeRevision('rev-1')
    await settle()

    expect(ok).toBe(true)
    expect(retryMock).toHaveBeenCalledTimes(1)
    expect(retryMock.mock.calls[0][0]).toBe('rev-1')
    expect(state().revisionAction).toBeNull()
  })

  it('e) 模板把发布/驳回事件接到确认请求，不直连 API', () => {
    // 根组件以 SSR 形态编译：模板里的 `@publish` / `@reject` 接线在 ssrRender 源码里可见。
    // 这条断言防的是「绕过确认框、把按钮直接接回 API」的回退。
    const handler = (App as unknown as { ssrRender?: unknown }).ssrRender
    expect(typeof handler).toBe('function')
    const source = String(handler)
    // 事件处理器必须指向确认请求；直连 publishKnowledgeRevision 就是绕过了确认框。
    expect(source).toContain('onPublish: ($event) => $setup.requestRevisionAction("publish", $event)')
    expect(source).toContain('onReject: ($event) => $setup.requestRevisionAction("reject", $event)')
    expect(source).toContain('onRetry: $setup.retryKnowledgeRevision')
    expect(source).not.toContain('onPublish: $setup.publishKnowledgeRevision')
    expect(source).not.toContain('onReject: $setup.rejectKnowledgeRevision')
    // 确认框本身也必须挂在模板里。
    expect(source).toContain('RevisionConfirmDialog')
  })
})

describe('B15-SP 员工视图接线（只加断言）', () => {
  it('模板包含 StaffView / ActivateAccountView 且按 staff 能力绘制', () => {
    const source = String((App as unknown as { ssrRender?: unknown }).ssrRender)
    expect(source).toContain('StaffView')
    expect(source).toContain('ActivateAccountView')
    expect(source).toMatch(/view === ["']staff["']/)
  })
})

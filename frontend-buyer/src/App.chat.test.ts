/**
 * 买家对话按账号隔离（B9-A）—— 从登录/退出的入口驱动，而不是只测 `restoreChat` 零件。
 *
 * <p>审计 #7：存档只记店铺，三条登录入口（一键体验 / 游客 / 口令）在会话写定后都不重读，
 * 换账号后上一位买家的对话与 `conversation` 仍留在页面上。这里实例化 `<script setup>`
 * 用的同一个 `createChatStore()`，用假存储走：
 * a) 同账号进入恢复上一条对话；
 * b) 换账号进入后对话为空、本地键被删；
 * c) 落盘载荷含当前 `customerId`；
 * d) 退出后对话为空、键被删。
 *
 * <p>不依赖网络与 DOM：`session()` / `storeCode()` 都注入假实现。
 */
import { describe, expect, it } from 'vitest'
import { createChatStore, type ChatStoreStorage } from './App.vue'
import type { Session } from './types'

const KEY = 'shoppilot.buyer.chat'

interface FakeStorage extends ChatStoreStorage {
  readonly size: number
}

/** `sessionStorage` 的内存替身：只实现工厂用到的三个方法。 */
function memoryStorage(initial: Record<string, string> = {}): FakeStorage {
  const store = new Map(Object.entries(initial))
  return {
    getItem: (key) => store.get(key) ?? null,
    setItem: (key, value) => {
      store.set(key, value)
    },
    removeItem: (key) => {
      store.delete(key)
    },
    get size() {
      return store.size
    },
  }
}

function sessionOf(customerId: string, tenantId = 'T001'): Session {
  return {
    token: `token-${customerId}`,
    accountId: null,
    username: `buyer-${customerId}`,
    role: 'BUYER',
    tenantId,
    customerId,
    displayName: null,
  }
}

/** 一份属于 C001 的存档：会话号 + 两条消息。 */
function storedForC001(): string {
  return JSON.stringify({
    tenantId: 'T001',
    customerId: 'C001',
    conversation: 'buyer-1',
    messages: [
      { role: 'user', text: '查订单' },
      { role: 'assistant', text: '好的', conversationId: 'buyer-1' },
    ],
  })
}

function makeStore(storage: FakeStorage, initialSession: Session | null) {
  let current = initialSession
  const store = createChatStore({
    storage,
    key: KEY,
    session: () => current,
    storeCode: () => 'T001',
  })
  store.enter()
  return {
    store,
    /** 模拟登录入口：会话写定后重读（与 App.vue 的调用顺序一致）。 */
    enterAs(session: Session | null) {
      current = session
      store.enter()
    },
  }
}

describe('买家对话按账号隔离（B9-A）', () => {
  it('a) 同账号进入：恢复上一条对话与会话号', () => {
    const storage = memoryStorage({ [KEY]: storedForC001() })
    const { store } = makeStore(storage, sessionOf('C001'))

    expect(store.messages.value.map((message) => message.text)).toEqual(['查订单', '好的'])
    expect(store.conversation.value).toBe('buyer-1')
    expect(storage.getItem(KEY)).not.toBeNull()
  })

  it('b) 换账号进入：对话与 conversation 清空，本地键被删', () => {
    const storage = memoryStorage({ [KEY]: storedForC001() })
    const { store, enterAs } = makeStore(storage, sessionOf('C001'))
    expect(store.messages.value).toHaveLength(2)

    enterAs(sessionOf('C002'))

    expect(store.messages.value).toEqual([])
    expect(store.conversation.value).toBe('')
    expect(storage.getItem(KEY)).toBeNull()
    expect(storage.size).toBe(0)
  })

  it('b2) 旧载荷没有 customerId：有身份的买家进入时同样丢弃', () => {
    const legacy = JSON.stringify({
      tenantId: 'T001',
      conversation: 'buyer-old',
      messages: [{ role: 'user', text: '上一位买家的提问' }],
    })
    const storage = memoryStorage({ [KEY]: legacy })
    const { store } = makeStore(storage, sessionOf('C001'))

    expect(store.messages.value).toEqual([])
    expect(store.conversation.value).toBe('')
    expect(storage.getItem(KEY)).toBeNull()
  })

  it('c) 落盘载荷含当前 customerId 与店铺归属', () => {
    const storage = memoryStorage()
    const { store } = makeStore(storage, sessionOf('C002'))
    store.messages.value.push({ role: 'user', text: '新买家的提问' })
    store.conversation.value = 'buyer-2'

    store.persist()

    const parsed = JSON.parse(storage.getItem(KEY) ?? '{}')
    expect(parsed.tenantId).toBe('T001')
    expect(parsed.customerId).toBe('C002')
    expect(parsed.conversation).toBe('buyer-2')
    expect(parsed.messages).toEqual([{ role: 'user', text: '新买家的提问' }])
  })

  it('d) 退出后：对话为空、键被删', () => {
    const storage = memoryStorage()
    const { store } = makeStore(storage, sessionOf('C001'))
    store.messages.value.push({ role: 'user', text: '退出前的提问' })
    store.conversation.value = 'buyer-1'
    store.persist()
    expect(storage.getItem(KEY)).not.toBeNull()

    store.clear()

    expect(store.messages.value).toEqual([])
    expect(store.conversation.value).toBe('')
    expect(storage.getItem(KEY)).toBeNull()
  })

  it('重新进入同一账号不会读到别人的键：没有存档时就是空对话', () => {
    const storage = memoryStorage()
    const { store, enterAs } = makeStore(storage, null)
    expect(store.messages.value).toEqual([])

    enterAs(sessionOf('C001'))
    expect(store.messages.value).toEqual([])
    expect(store.conversation.value).toBe('')
  })
})

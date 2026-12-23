<script lang="ts">
/**
 * 反馈回执的落库判定（b3-sp-feedback，从 `submitFeedback` 的 2xx 判断下沉）。
 *
 * <p>网关在 biz-mock 不可达时仍回 200，但 `feedbackId` 是 null：那只说明**网关收下了请求**，
 * 不说明反馈写进了表。以前这里只看状态码，页面就把「没落库」标成「已评价」并清掉草稿，
 * 买家以为票投出去了，实际复核队列里什么都没有。
 *
 * <p>判定与状态转移都放在模块作用域，Vitest 可以直接喂回执断言结果，不必挂 DOM。
 */
import { ref as vueRef, type Ref } from 'vue'
import type { ApiResult } from 'frontend-shared'
import type { FeedbackAck, MyOrder, OrderDetail, OrderLogistics } from './api'
import type { Session } from './types'
import type { ChatMessage } from './lib/format'
import { restoreChat, serializeChat } from './lib/chat'

/** `settleFeedback` 需要改写的消息字段（`ChatMessage` 的结构子集）。 */
export interface FeedbackTarget {
  feedback?: 'UP' | 'DOWN'
  feedbackState?: 'sending' | 'done'
  feedbackError?: string
}

/** 页面级草稿：评哪一条、投什么票。 */
export interface FeedbackDraft {
  index: number
  verdict: 'UP' | 'DOWN'
}

/**
 * 只有 2xx 且 `feedbackId` 非空，才说明下游真的写了库。
 *
 * <p>空串按未落库处理：回执里有 id 但对端给了空白值，同样不能当成已评价。
 */
export function deliveredFeedbackId(result: ApiResult<FeedbackAck>): string | null {
  if (result.status < 200 || result.status >= 300) return null
  const id = 'feedbackId' in result.body ? result.body.feedbackId : null
  return typeof id === 'string' && id.trim() !== '' ? id : null
}

/**
 * 把一次反馈回执落到消息对象上。
 *
 * <p>失败时把状态退回「未评」并写可见错误，草稿原样返回——用户可以改原因再试；
 * 成功才写 `feedback` 并进入 `done`。
 *
 * @return 仍要保留的草稿；null 表示已落库，调用方可以清掉草稿与原因。
 */
export function settleFeedback(
  target: FeedbackTarget,
  draft: FeedbackDraft,
  result: ApiResult<FeedbackAck>,
  failureText: string,
): FeedbackDraft | null {
  if (!deliveredFeedbackId(result)) {
    target.feedbackState = undefined
    target.feedbackError =
      result.status >= 200 && result.status < 300
        ? '反馈未送达，请重试'
        : failureText
    return draft
  }
  target.feedback = draft.verdict
  target.feedbackState = 'done'
  target.feedbackError = ''
  return null
}

/** 一张展开卡重拉后的结果；某一路失败时为 null，由调用方决定是否保留旧值。 */
export interface ExpandedOrderData<TDetail, TLogistics> {
  detail: TDetail | null
  logistics: TLogistics | null
  error: string
  /** 物流一路的失败文案（b5-sp-logistics）；空串表示拿到了可信回执。 */
  logisticsError: string
}

/**
 * 物流回执是否可信（b5-sp-logistics）。
 *
 * <p>`request()` 在响应体不是 JSON 时仍返回原 HTTP 状态（可能是 200）加 `{message}`，
 * 所以只看 `status === 200` 会把「回执解析失败」读成「确实没有轨迹」。这里按形状判定：
 * 只有带 `nodes` 数组的对象才是物流回执；空数组是合法的「确实无轨迹」。
 */
export function isLogisticsReceipt(body: unknown): body is OrderLogistics {
  if (!body || typeof body !== 'object' || Array.isArray(body)) return false
  return Array.isArray((body as { nodes?: unknown }).nodes)
}

/** 一次物流读取的结局；`logistics` 非 null 且 `nodes` 为空才是「确实没有轨迹」。 */
export interface LogisticsRead {
  logistics: OrderLogistics | null
  error: string
}

/**
 * 把一次物流回执折成「有轨迹 / 确实为空 / 失败」三种结局（b5-sp-logistics）。
 *
 * <p>非 2xx、网络异常（status 0）与 200 但回执形状不对都算失败；失败文案统一以
 * 「物流查询失败」开头，卡片据此画错误态而不是空态。
 */
export function readLogistics(
  result: ApiResult<unknown>,
  describeFailure: (result: ApiResult<unknown>) => string,
): LogisticsRead {
  if (result.status !== 200) {
    return { logistics: null, error: `物流查询失败：${describeFailure(result)}` }
  }
  if (!isLogisticsReceipt(result.body)) {
    return { logistics: null, error: '物流查询失败：回执无法解析' }
  }
  return { logistics: result.body, error: '' }
}

/**
 * 刷新列表后该重拉哪张展开卡（b4-sp-orders）。
 *
 * <p>`docs/trial/trial-script.md` 的 T06 把「买家刷新订单卡」当作审批结果的读回动作。
 * 只更新列表不够：状态、退款进度与物流都在详情/物流接口里。没有展开卡（空串）或
 * 该单已不在列表里都返回空串，调用方据此不发额外请求。
 */
export function expandedOrderToReload(
  expandedOrderNo: string,
  orders: readonly { orderNo: string }[],
): string {
  if (!expandedOrderNo) return ''
  return orders.some((order) => order.orderNo === expandedOrderNo) ? expandedOrderNo : ''
}

/**
 * 并行拉取一张展开卡的详情与物流（b4-sp-orders 从 `toggleOrder` 下沉）。
 *
 * <p>`stillCurrent` 在响应落地前再问一次：刷新与用户切换/收起并发时，过期响应直接丢弃，
 * 不能把已经换过的卡片覆盖成上一张。返回 null 即「这次读取已过期」，调用方不得写回。
 *
 * <p>传 `describeFailure` 而不是直接导入 `describe`，是因为本块与 `<script setup>` 编译进
 * 同一个模块，重复导入同名绑定会冲突；调用点各自注入自己的失败文案。
 */
export async function loadExpandedOrder<TDetail, TLogistics>(
  token: string,
  orderNo: string,
  fetchDetail: (token: string, orderNo: string) => Promise<ApiResult<TDetail>>,
  fetchLogistics: (token: string, orderNo: string) => Promise<ApiResult<TLogistics>>,
  stillCurrent: () => boolean,
  describeFailure: (result: ApiResult<unknown>) => string,
  readLogisticsReceipt: (
    result: ApiResult<unknown>,
    describeFailure: (result: ApiResult<unknown>) => string,
  ) => { logistics: TLogistics | null; error: string },
): Promise<ExpandedOrderData<TDetail, TLogistics> | null> {
  const [detail, logistics] = await Promise.all([
    fetchDetail(token, orderNo),
    fetchLogistics(token, orderNo),
  ])
  if (!stillCurrent()) return null
  const logisticsRead = readLogisticsReceipt(logistics, describeFailure)
  return {
    detail: detail.status === 200 ? (detail.body as TDetail) : null,
    logistics: logisticsRead.logistics,
    error: detail.status === 200 ? '' : describeFailure(detail),
    logisticsError: logisticsRead.error,
  }
}

/** 订单面板需要的下游能力；入口保持注入，测试可喂假实现而不挂 DOM。 */
export interface OrdersPanelDeps {
  token: () => string | null
  fetchOrders: (token: string) => Promise<ApiResult<MyOrder[]>>
  fetchDetail: (token: string, orderNo: string) => Promise<ApiResult<OrderDetail>>
  fetchLogistics: (token: string, orderNo: string) => Promise<ApiResult<OrderLogistics>>
  describeFailure: (result: ApiResult<unknown>) => string
}

/**
 * 订单列表与展开卡的完整状态机（b4-sp-orders）。
 *
 * <p>从 `<script setup>` 原样下沉：`toggleOrder()` 是用户展开/收起入口，`refreshOrders()`
 * 是侧栏「刷新」入口，两者共用同一份展开态、读取序号与守卫。下沉的目的不是拆 helper，
 * 而是让测试能从**入口函数**走完整链路：展开 → 刷新 → 断言重拉与写回，而不是只测
 * 被入口调用的零件——上一版正是零件全绿、`refreshOrders()` 却没接线。
 *
 * <p>`token()` 每次调用时取当前会话：登出后刷新应只清列表，不发请求。
 */
export function createOrdersPanel(deps: OrdersPanelDeps) {
  const orders = vueRef<MyOrder[]>([])
  const ordersLoading = vueRef(false)
  const orderError = vueRef('')
  /** 展开中的订单号（round44 票 189）：空串表示全部收起。 */
  const expandedOrderNo = vueRef('')
  const orderDetail = vueRef<OrderDetail | null>(null)
  const orderLogistics = vueRef<OrderLogistics | null>(null)
  const orderDetailLoading = vueRef(false)
  const orderDetailError = vueRef('')
  /**
   * 物流失败态与重试在途态（b5-sp-logistics）。
   *
   * <p>之前只有 `orderLogistics: null`：失败与「确实没有轨迹」共用同一个空态。现在失败
   * 单独记一行文案，卡片据此画「物流查询失败 + 重试」，不再伪装成「还没有轨迹」。
   */
  const orderLogisticsError = vueRef('')
  const orderLogisticsLoading = vueRef(false)
  /**
   * 展开卡的读取序号（b4-sp-orders）：切换、收起、刷新都会递增。
   *
   * <p>只比对订单号不够——A→刷新→B→再切回 A 时，A 的旧响应会命中同号而覆盖新数据。
   * 响应落地前同时核对序号与当前展开号，过期的直接丢弃。
   */
  let orderLoadSeq = 0

  /** 某次读取是否仍是当前展开卡：序号没被后来者顶掉，且订单号仍是用户看着的那张。 */
  function orderLoadGuard(seq: number, orderNo: string): () => boolean {
    return () => orderLoadSeq === seq && expandedOrderNo.value === orderNo
  }

  /** 收起并作废在途读取：否则回来的响应会把刚清掉的卡片又填上。 */
  function clearExpanded() {
    orderLoadSeq += 1
    expandedOrderNo.value = ''
    orderDetail.value = null
    orderLogistics.value = null
    orderDetailError.value = ''
    orderDetailLoading.value = false
    orderLogisticsError.value = ''
    orderLogisticsLoading.value = false
  }

  async function refreshOrders() {
    orderError.value = ''
    const token = deps.token()
    if (!token) {
      orders.value = []
      ordersLoading.value = false
      return
    }
    ordersLoading.value = true
    const result = await deps.fetchOrders(token)
    ordersLoading.value = false
    if (result.status !== 200 || !Array.isArray(result.body)) {
      orderError.value = deps.describeFailure(result)
      orders.value = []
      return
    }
    orders.value = result.body
    // 展开中的卡也要重拉（b4-sp-orders）：T06 让买家刷新卡片读回审批结果，
    // 只更新列表时卡里的状态、退款进度与物流还停在首次展开那一刻。
    const orderNo = expandedOrderToReload(expandedOrderNo.value, orders.value)
    if (!orderNo) {
      // 没展开就没有额外请求；原来展开的单已不在列表里才清空卡片。
      if (expandedOrderNo.value) clearExpanded()
      return
    }
    const seq = ++orderLoadSeq
    // 刷新会作废在途的重试：它的响应回来时守卫不过，不会再把加载态复位。
    orderLogisticsLoading.value = false
    const data = await loadExpandedOrder(
      token,
      orderNo,
      deps.fetchDetail,
      deps.fetchLogistics,
      orderLoadGuard(seq, orderNo),
      deps.describeFailure,
      readLogistics,
    )
    if (!data) return
    orderDetailLoading.value = false
    // 刷新是静默的：拿到的那一路写新值；失败的那一路保留卡上已有内容，不把卡片清空。
    if (data.detail) {
      orderDetail.value = data.detail
      orderDetailError.value = ''
    } else if (!orderDetail.value) {
      orderDetailError.value = data.error
    }
    if (data.logistics) {
      orderLogistics.value = data.logistics
      orderLogisticsError.value = ''
    } else if (!orderLogistics.value) {
      // 卡上本来就没有轨迹时，失败才亮出来；已有轨迹则保留（b5-sp-logistics）。
      orderLogisticsError.value = data.logisticsError
    }
  }

  /**
   * 展开 / 收起一张订单的深度卡（round44 票 189）。
   *
   * <p>详情与物流并行拉；期间用户切到别的单，回来的响应直接丢弃——否则慢响应会把
   * 当前展开的卡片覆盖成上一张的内容。
   */
  async function toggleOrder(orderNo: string) {
    if (expandedOrderNo.value === orderNo) {
      clearExpanded()
      return
    }
    expandedOrderNo.value = orderNo
    orderDetail.value = null
    orderLogistics.value = null
    orderDetailError.value = ''
    orderLogisticsError.value = ''
    orderLogisticsLoading.value = false
    const token = deps.token()
    if (!token) return
    const seq = ++orderLoadSeq
    orderDetailLoading.value = true
    const data = await loadExpandedOrder(
      token,
      orderNo,
      deps.fetchDetail,
      deps.fetchLogistics,
      orderLoadGuard(seq, orderNo),
      deps.describeFailure,
      readLogistics,
    )
    if (!data) return
    orderDetailLoading.value = false
    orderDetail.value = data.detail
    orderLogistics.value = data.logistics
    orderDetailError.value = data.error
    orderLogisticsError.value = data.logisticsError
  }

  /**
   * 只重拉当前展开订单的物流（b5-sp-logistics）。
   *
   * <p>失败态下的「重试」不整页刷新，也不重拉列表与详情：刚才失败的只有物流这一路。
   * 序号照常递增，切换订单、收起或再次重试都会作废这次读取；按钮的禁用态由
   * `orderLogisticsLoading` 决定，在途时重复点击直接返回。
   *
   * <p>在途期间**不清错误文案**：卡片以「有错误」为条件画失败态，先清掉会把错误文案与
   * 重试按钮一起摘掉，`disabled` 与「重试中…」就永远没有机会显示。错误只在拿到成功回执
   * 后由 `readLogistics` 返回的空串清除；失败则覆盖回新的失败文案。
   */
  async function retryLogistics() {
    const orderNo = expandedOrderNo.value
    if (!orderNo || orderLogisticsLoading.value) return
    const token = deps.token()
    if (!token) return
    const seq = ++orderLoadSeq
    orderLogisticsLoading.value = true
    const result = await deps.fetchLogistics(token, orderNo)
    if (!orderLoadGuard(seq, orderNo)()) return
    orderLogisticsLoading.value = false
    const read = readLogistics(result, deps.describeFailure)
    orderLogistics.value = read.logistics
    orderLogisticsError.value = read.error
  }

  /** 登出：清列表与展开卡，并作废任何在途读取。 */
  function resetOrders() {
    clearExpanded()
    orders.value = []
    ordersLoading.value = false
    orderError.value = ''
  }

  return {
    orders,
    ordersLoading,
    orderError,
    expandedOrderNo,
    orderDetail,
    orderLogistics,
    orderDetailLoading,
    orderDetailError,
    orderLogisticsError,
    orderLogisticsLoading,
    refreshOrders,
    toggleOrder,
    retryLogistics,
    resetOrders,
  }
}

/** 对话存档需要的最小存储面：浏览器传 `sessionStorage`，测试喂假实现。 */
export interface ChatStoreStorage {
  getItem(key: string): string | null
  setItem(key: string, value: string): void
  removeItem(key: string): void
}

export interface ChatStoreDeps {
  storage: ChatStoreStorage
  /** 存档键（本标签页一份）。 */
  key: string
  /** 当前登录态：每次调用时取，令牌刷新 / 换账号后不用重新绑定。 */
  session: () => Session | null
  /** 没有登录态时的店铺码（刷新页面 / 未登录时决定存档归属）。 */
  storeCode: () => string
}

export interface ChatStore {
  messages: Ref<ChatMessage[]>
  conversation: Ref<string>
  /** 会话写定后按当前会话重读；换账号、换店或旧载荷缺身份时清空并删键。 */
  enter(): void
  /** 落盘；没有会话时删键。 */
  persist(): void
  /** 退出：清空内存对话并删本地键。 */
  clear(): void
}

/**
 * 「按会话恢复 / 落盘 / 清空」的完整状态机（B9-A，与 `createOrdersPanel` 同一先例）。
 *
 * <p>从 `<script setup>` 下沉的原因不是拆 helper：审计 #7 的问题是**登录入口从不重读对话**，
 * 只把判定写进 `restoreChat` 仍然会在「换账号进入」这一步断掉。测试因此从 `enter()` /
 * `persist()` / `clear()` 这三个入口驱动，走的就是登录门与退出按钮的同一条路径。
 *
 * <p>存档归属 = 会话的租户 + 买家号；两者任一不同（或存档里没有买家号）都整份丢弃，
 * 页面上的对话与 `conversation` 一并清空。
 */
export function createChatStore(deps: ChatStoreDeps): ChatStore {
  const messages = vueRef<ChatMessage[]>([])
  const conversation = vueRef('')

  function enter(): void {
    const session = deps.session()
    const tenantId = session?.tenantId?.trim() || deps.storeCode().trim()
    const { chat, discard } = restoreChat(
      deps.storage.getItem(deps.key),
      tenantId,
      session?.customerId ?? '',
    )
    if (discard) deps.storage.removeItem(deps.key)
    conversation.value = chat.conversation
    messages.value = chat.messages
  }

  function persist(): void {
    const session = deps.session()
    if (!session) {
      deps.storage.removeItem(deps.key)
      return
    }
    try {
      deps.storage.setItem(
        deps.key,
        serializeChat(session.tenantId, conversation.value, messages.value, session.customerId ?? ''),
      )
    } catch {
      // 存不下就算了：内存里的对话仍然可用（round46 票 192）。
    }
  }

  function clear(): void {
    conversation.value = ''
    messages.value = []
    deps.storage.removeItem(deps.key)
  }

  return { messages, conversation, enter, persist, clear }
}
</script>

<script setup lang="ts">
/**
 * 买家中心（round27 票 93 / ADR 0057；round44 票 188 拆成组件）。
 *
 * <p>这一版只做一件事：让买家打开页面就看到「这是哪家店、能帮什么、怎么开始」，
 * 而不是一张需要先问运维要账号的空白表单。容器演示档用一键体验买家进入；
 * 非演示档自动回落到口令登录，不把「端点没开」写成一句死路。
 *
 * <p>拆分后的状态归属：**所有状态都在这个文件里**。子组件只收 `props`、只发 `emits`，
 * 不持有副本——`session` 一份喂登录门、每个 API 调用和 gate/layout 切换，
 * 复制出去就会出现「登录了但没登录」。
 */
import { computed, nextTick, onMounted, onUnmounted, provide, reactive, ref, watch } from 'vue'
import {
  answerFeedback,
  demoBuyerLogin,
  describe,
  guestSession,
  login,
  messageOf,
  myOrders,
  myTicket,
  myTickets,
  orderDetail as loadOrderDetail,
  orderLogistics as loadOrderLogistics,
  storeProfile,
  streamAnswer,
} from './api'
import { logoutSession, refreshSession, setRefreshHandler, setUnauthorizedHandler } from 'frontend-shared'
import { STATUS_LABEL, type CitationDetail, type Ticket } from './types'
import { appendAgentStep } from './lib/format'
import { beginAnswer, settleAnswer } from './lib/chat'
import { restoreSession } from './lib/session'
import TopBar from './components/TopBar.vue'
import StoreCard from './components/StoreCard.vue'
import LoginGate from './components/LoginGate.vue'
import ChatThread from './components/ChatThread.vue'
import Composer from './components/Composer.vue'
import SideActivity from './components/SideActivity.vue'
import { ORDER_LOGISTICS_FAILURE_KEY } from './components/OrderCard.vue'
import ServiceCard from './components/ServiceCard.vue'
import TicketDrawer from './components/TicketDrawer.vue'
import SessionDrawer from './components/SessionDrawer.vue'
import PasswordDialog from './components/PasswordDialog.vue'

const STORAGE_KEY = 'shoppilot.buyer.session'
/** 对话按标签页存档（round46 票 192）：刷新不丢消息与会话 ID，关标签页即散。 */
const CHAT_STORAGE_KEY = 'shoppilot.buyer.chat'

/** 店铺码来自 URL；缺省时不猜、也不退回内部 id 输入框（ADR 0070 B2）。 */
const STORE_PARAMS = new URLSearchParams(window.location.search)
const STORE_CODE = (STORE_PARAMS.get('store') ?? '').trim()
const AUTO_GUEST = !['0', 'false', 'off'].includes((STORE_PARAMS.get('guest') ?? '').trim().toLowerCase())

const tenant = ref(STORE_CODE)
const storeName = ref('')
const storeBusiness = ref('')
const storeGuarantees = ref('')
const guestMode = ref(false)
const demoMode = ref(false)
const guestError = ref('')
const username = ref('')
const password = ref('')
const showLogin = ref(false)
const showPassword = ref(false)
const showSession = ref(false)
const demoLoading = ref(false)
const session = ref<Session | null>(readStoredSession())
const loginError = ref('')

/** 聊天主区（round47 票 196）：窄屏点「问问这单」后滚回这里。 */
const buyerMain = ref<HTMLElement | null>(null)

const query = ref('')
const asking = ref(false)
const inFlight = ref<AbortController | null>(null)
/**
 * 本标签页的对话；刷新后从 `sessionStorage` 恢复（round46 票 192）。
 *
 * <p>B9-A：恢复、落盘与清空都走 `createChatStore()`，由登录入口在会话写定后 `enter()`。
 * 换账号时旧对话与 `conversation` 一并清空，本地键删除，不在同店买家之间串号。
 */
const chatStore = createChatStore({
  storage: sessionStorage,
  key: CHAT_STORAGE_KEY,
  session: () => session.value,
  storeCode: () => STORE_CODE,
})
chatStore.enter()
const messages = chatStore.messages
const tickets = ref<Ticket[]>([])
const ticketsLoading = ref(false)
const ticketError = ref('')
/**
 * 订单列表与展开卡（b4-sp-orders）：状态机在 `createOrdersPanel()`，这里只注入真实下游。
 *
 * <p>入口函数仍是 `refreshOrders` / `toggleOrder`，模板与各调用点不变；测试用同一工厂
 * 喂假实现，因此覆盖的是入口接线而不是旁路 helper。
 */
const {
  orders,
  ordersLoading,
  orderError,
  expandedOrderNo,
  orderDetail,
  orderLogistics,
  orderDetailLoading,
  orderDetailError,
  orderLogisticsError,
  orderLogisticsLoading,
  refreshOrders,
  toggleOrder,
  retryLogistics,
  resetOrders,
} = createOrdersPanel({
  token: () => session.value?.token ?? null,
  fetchOrders: myOrders,
  fetchDetail: loadOrderDetail,
  fetchLogistics: loadOrderLogistics,
  describeFailure: (failure) => describe(failure, ''),
})

/**
 * 物流失败态与重试入口下发给展开卡（b5-sp-logistics）。
 *
 * <p>状态本来就在这一层（与详情共用一份展开态），但本轮契约的 Allowed paths 不含
 * `SideActivity.vue`，中间层不能加 props/emits。用 provide/inject 跨过中间层传同一份
 * 状态，而不是在卡片里复制一份或在中间层加一层转发——两个入口（展开/刷新与重试）
 * 仍只改这一份 `orderLogistics`。
 */
provide(
  ORDER_LOGISTICS_FAILURE_KEY,
  reactive({
    error: orderLogisticsError,
    loading: orderLogisticsLoading,
    retry: retryLogistics,
  }),
)

const sideTab = ref<'orders' | 'tickets'>('orders')
const showAllOrders = ref(false)
const showAllTickets = ref(false)
const mobileSideOpen = ref(false)
const sideClose = ref<HTMLButtonElement | null>(null)
const now = ref(Date.now())

// ── 显式反馈（round45 票 191）───────────────────────────────────────────────
// 一条回答下面的「有用 / 没用」。点踩落 biz-mock 的 feedback 表 → 进复核队列 →
// 工作台的知识飞轮，这是 round43 那条链在产品里的**唯一真实起点**（门禁脚本此前是直接 fetch）。
// 表单草稿（评哪一条、投什么票、写了什么原因）是页面级状态，所以留在根组件。
const feedbackDraft = ref<{ index: number; verdict: 'UP' | 'DOWN' } | null>(null)
const feedbackReason = ref('')
const feedbackInFlight = ref(false)

// UX-03：工单详情抽屉。选中后轮询进度，结单后停止。
const selectedTicket = ref<Ticket | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const progressNote = ref('')
let detailTimer = 0

/** SLA 文案要跟着时间走；这个时钟以前没有句柄也没有清理，是实打实的泄漏（票 188 修）。 */
let clockTimer = 0

// 登录前拿不到店名时显示「本店」，不把内部租户号 T001 当产品文案。
const storeLabel = computed(() => storeName.value || '本店')

/**
 * 买家展示名：优先用令牌里的 `displayName`，没有时才回退到账号。
 *
 * <p>`guest` 是免密入口的内部账号，不能直接出现在页面上；侧栏会话信息与顶栏
 * 共用这一个展示名，避免同一身份在一屏里出现两种说法。
 */
const who = computed(() => {
  const current = session.value
  if (!current) return ''
  const display = current.displayName?.trim()
  if (display) return display
  return current.username === 'guest' ? '访客' : current.username
})

interface HelpCategory {
  key: string
  title: string
  hint: string
  questions: string[]
}

/**
 * 帮助首页按「要办的事」分类，而不是按演示话术列三条。
 *
 * <p>酒店与生鲜店有各自的业务语言，直接复用通用退换货清单会让买家第一眼就觉得
 * 「这不是我们店」。分类只改入口文案，不改任何问答链路。
 */
const HELP_CATEGORIES = computed<HelpCategory[]>(() => {
  if (tenant.value === 'T004') {
    return [
      { key: 'stay', title: '入住与退房', hint: '时间、加床与到店安排', questions: ['入住和退房时间是几点？', '能不能加床？'] },
      { key: 'change', title: '订单变更', hint: '取消、改期与担保规则', questions: ['订错了能不能免费取消？', '可以改期吗？'] },
      { key: 'invoice', title: '发票与报销', hint: '开票主体与抬头', questions: ['怎么开发票？', '发票能开公司抬头吗？'] },
      { key: 'service', title: '到店服务', hint: '停车、延迟退房等', questions: ['可以延迟退房吗？', '酒店有停车场吗？'] },
    ]
  }
  if (tenant.value === 'T002') {
    return [
      { key: 'fresh', title: '生鲜理赔', hint: '坏果、死蟹与冷链异常', questions: ['生鲜坏了怎么赔', '死蟹签收后怎么申请'] },
      { key: 'refund', title: '退货退款', hint: '无理由、运费与退款进度', questions: ['七天无理由怎么退', '退货运费谁承担'] },
      { key: 'logistics', title: '物流与签收', hint: '查件、延误与破损', questions: ['查一下订单 90001 的物流', '冷链延误怎么办'] },
      { key: 'promo', title: '优惠与价保', hint: '优惠券、价保与活动规则', questions: ['坏果理赔影响优惠券吗', '下单后降价能价保吗'] },
    ]
  }
  return [
    { key: 'logistics', title: '查订单与物流', hint: '状态、金额与轨迹', questions: ['查一下订单 90001 的物流', '签收时发现破损怎么办'] },
    { key: 'aftercare', title: '退换与理赔', hint: '按店铺政策办理', questions: ['七天无理由怎么退', '生鲜坏果怎么理赔'] },
    { key: 'human', title: '转人工可追踪', hint: '答不了就转，给一张可追踪工单', questions: ['转人工', '我要转人工'] },
  ]
})

/** 会话号取最近一条回答携带的 conversationId；没有回答时为空。 */
const conversationId = computed(() => {
  for (let i = messages.value.length - 1; i >= 0; i -= 1) {
    const id = messages.value[i].conversationId
    if (id) return id
  }
  return ''
})

/** 会话头与侧栏的订单上下文：优先当前展开的订单，其次最近一条消息里出现的订单号。 */
const ORDER_NO_RE = /\b(?:ORD-\d{8}-\d{4}|\d{5,})\b/
const orderContextNo = computed(() => {
  if (expandedOrderNo.value) return expandedOrderNo.value
  for (let i = messages.value.length - 1; i >= 0; i -= 1) {
    const match = messages.value[i].text.match(ORDER_NO_RE)
    if (match) return match[0]
  }
  return ''
})

async function loadStoreInfo() {
  if (!session.value) return
  const result = await storeProfile(session.value.token)
  if (result.status !== 200) return
  const profile = result.body as { name?: string; business?: string; guarantees?: string }
  if (profile.name) storeName.value = profile.name
  storeBusiness.value = profile.business ?? ''
  storeGuarantees.value = profile.guarantees ?? ''
}

/**
 * 一键体验买家：服务端持有演示口令，浏览器只拿令牌。
 * 失败时把原因写出来并展开口令登录，不把首屏留成空白。
 */
async function enterAsDemoBuyer(): Promise<boolean> {
  if (demoLoading.value) return false
  if (!tenant.value.trim()) {
    guestError.value = '缺少店铺码：请通过店铺链接进入（例如 /buyer/?store=T001）'
    showLogin.value = true
    return false
  }
  demoLoading.value = true
  guestError.value = ''
  const result = await demoBuyerLogin(tenant.value.trim())
  demoLoading.value = false
  if (result.status !== 200 || !result.body || !(result.body as Session).token) {
    guestError.value = result.status === 404
      ? '当前部署未开启一键体验，请用买家账号登录'
      : describe(result, '一键体验暂时不可用')
    showLogin.value = true
    return false
  }
  session.value = result.body as Session
  demoMode.value = true
  guestMode.value = false
  loginError.value = ''
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(result.body))
  // 会话写定后按当前账号重读对话（B9-A）：同账号接着上次的对话，换账号则整份丢弃。
  chatStore.enter()
  await Promise.all([refreshTickets(), refreshOrders(), loadStoreInfo()])
  return true
}

/**
 * 游客身份：本机回环栈的免密入口。容器档会 404，随后尝试一键体验买家；
 * 两者都不可用时才显示口令登录。
 */
async function enterAsGuest(): Promise<boolean> {
  guestError.value = ''
  if (!tenant.value.trim()) return false
  const result = await guestSession(tenant.value.trim())
  if (result.status === 200 && result.body) {
    session.value = result.body as Session
    guestMode.value = true
    demoMode.value = false
    loginError.value = ''
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify(result.body))
    // 会话写定后按当前账号重读对话（B9-A）：同账号接着上次的对话，换账号则整份丢弃。
    chatStore.enter()
    // 游客令牌能读到的就是这位买家自己的数据，进入后立刻拉，不等用户点刷新（round46 票 192）。
    await Promise.all([refreshTickets(), refreshOrders(), loadStoreInfo()])
    return true
  }
  if (result.status === 404) {
    return enterAsDemoBuyer()
  }
  guestError.value = result.status === 0
    ? (messageOf(result.body) ?? '网关不可达')
    : (messageOf(result.body) ?? `进入失败（HTTP ${result.status}）`)
  showLogin.value = true
  return false
}

async function doLogin() {
  loginError.value = ''
  if (!tenant.value.trim()) {
    loginError.value = '缺少店铺码：请通过店铺链接进入（例如 /buyer/?store=T001）'
    return
  }
  const result = await login(tenant.value.trim(), username.value.trim(), password.value)
  if (result.status !== 200) {
    loginError.value = result.status === 0
      ? (messageOf(result.body) ?? '网关不可达')
      : (messageOf(result.body) ?? `登录失败（HTTP ${result.status}）`)
    session.value = null
    clearStoredSession()
    return
  }
  session.value = result.body as Session
  demoMode.value = false
  guestMode.value = false
  showLogin.value = false
  password.value = ''
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(result.body))
  // 会话写定后按当前账号重读对话（B9-A）：同账号接着上次的对话，换账号则整份丢弃。
  chatStore.enter()
  await Promise.all([refreshTickets(), refreshOrders(), loadStoreInfo()])
}

/**
 * 会话失效（round47 票 195）：带令牌的请求收到 401 时回到登录门。
 *
 * <p>**不清对话与工单**：令牌过期不等于这些数据作废，重新登录后仍在；
 * 只清登录态与进行中的流，避免回答写进已经不属于任何人的页面。
 */
function onUnauthorized() {
  stopAnswer()
  session.value = null
  demoMode.value = false
  guestMode.value = false
  clearStoredSession()
  guestError.value = ''
  loginError.value = '登录已失效，请重新登录'
  showLogin.value = true
  ticketsLoading.value = false
  ordersLoading.value = false
}

/**
 * 401 单飞刷新（round56 票 224 / ADR 0086）：刷新只走 HttpOnly Cookie，
 * 成功后把新 access token 写回会话并重试原请求一次；失败才走 `onUnauthorized`。
 */
async function renewSession(): Promise<string | null> {
  const result = await refreshSession()
  if (result.status !== 200 || !('token' in result.body) || !result.body.token) return null
  const renewed = result.body
  if (!session.value) return null
  session.value = {
    ...session.value,
    token: renewed.token,
    accountId: renewed.accountId ?? session.value.accountId,
    role: renewed.role ?? session.value.role,
    tenantId: renewed.tenantId ?? session.value.tenantId,
    customerId: renewed.customerId ?? session.value.customerId,
    displayName: renewed.displayName ?? session.value.displayName,
  }
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(session.value))
  return renewed.token
}

function signOut() {
  // 先中止还在跑的 SSE（round46 票 192）：否则退出后回答仍会继续写进已清空的页面。
  stopAnswer()
  session.value = null
  demoMode.value = false
  guestMode.value = false
  loginError.value = ''
  showLogin.value = true
  clearStoredSession()
  // 退出清空内存对话与本地键（B9-A）：B9 之前这里只删键，内存里的对话要等页面刷新才散。
  chatStore.clear()
  tickets.value = []
  ticketError.value = ''
  resetOrders()
  // 撤销 refresh 族；即使网关不可达也继续清本地会话（登出必须本地先行）。
  void logoutSession()
  asking.value = false
  feedbackDraft.value = null
  feedbackReason.value = ''
  feedbackInFlight.value = false
  closeTicket()
}

/**
 * 改密成功（ADR 0086）：服务端已撤销全部 refresh，当前 access 只到 TTL。
 * 产品上直接回登录门，避免用户以为「还在会话里」。
 */
function onPasswordChanged() {
  showPassword.value = false
  session.value = null
  demoMode.value = false
  guestMode.value = false
  clearStoredSession()
  loginError.value = '口令已更新，请用新口令重新登录'
  showLogin.value = true
}

async function askQuick(question: string) {
  if (asking.value) return
  if (!session.value) {
    const entered = await enterAsDemoBuyer()
    if (!entered) return
  }
  query.value = question
  await ask()
}

async function askOrder(order: MyOrder) {
  mobileSideOpen.value = false
  query.value = `帮我查一下订单 ${order.orderNo} 的物流`
  // 窄屏是单列（先聊天后侧栏）：不滚回去，用户只会看到按钮下方那句「已提交」。
  if (window.innerWidth <= 960) {
    buyerMain.value?.scrollIntoView({ block: 'start', behavior: 'smooth' })
  }
  await ask()
}

async function refreshTickets() {
  ticketError.value = ''
  if (!session.value) {
    tickets.value = []
    ticketsLoading.value = false
    return
  }
  ticketsLoading.value = true
  const result = await myTickets(session.value.token)
  ticketsLoading.value = false
  if (result.status !== 200 || !Array.isArray(result.body)) {
    ticketError.value = describe(result, '')
    tickets.value = []
    return
  }
  tickets.value = result.body
  const current = selectedTicket.value
  if (current) {
    const fresh = tickets.value.find((ticket) => ticket.id === current.id)
    if (fresh) selectedTicket.value = fresh
  }
}

/** 读取当前选中工单的详情；轮询时静默刷新，不闪加载态。 */
async function loadTicketDetail(showSpinner = true) {
  if (!session.value || !selectedTicket.value) return
  if (showSpinner) detailLoading.value = true
  detailError.value = ''
  const result = await myTicket(session.value.token, selectedTicket.value.id)
  detailLoading.value = false
  if (result.status !== 200 || !result.body || !(result.body as Ticket).id) {
    detailError.value = describe(result, '工单详情暂时读不到')
    return
  }
  const next = result.body as Ticket
  const previous = selectedTicket.value
  if (previous.status !== next.status) {
    progressNote.value = `进度已更新：${STATUS_LABEL[next.status] ?? next.status}`
  }
  selectedTicket.value = next
  const index = tickets.value.findIndex((ticket) => ticket.id === next.id)
  if (index >= 0) tickets.value[index] = next
  if (next.status === 'RESOLVED' && detailTimer) {
    window.clearInterval(detailTimer)
    detailTimer = 0
  }
}

function openTicket(ticket: Ticket) {
  mobileSideOpen.value = false
  selectedTicket.value = ticket
  detailError.value = ''
  progressNote.value = ''
  if (detailTimer) window.clearInterval(detailTimer)
  void loadTicketDetail(false)
  detailTimer = window.setInterval(() => {
    if (selectedTicket.value && selectedTicket.value.status !== 'RESOLVED') {
      void loadTicketDetail(false)
    }
  }, 8000)
}

function closeTicket() {
  selectedTicket.value = null
  detailError.value = ''
  progressNote.value = ''
  if (detailTimer) {
    window.clearInterval(detailTimer)
    detailTimer = 0
  }
}

/** 移动端抽屉：打开后焦点进入关闭按钮，Esc 可退出；背景不跟着滚。 */
watch(mobileSideOpen, async (open) => {
  if (open) {
    document.body.style.overflow = 'hidden'
    await nextTick()
    // 抽屉用 visibility 做开合；首帧仍是 hidden，focus() 会被浏览器忽略。
    // 等两帧让可见性生效后再把焦点送进关闭按钮。
    window.requestAnimationFrame(() => {
      window.requestAnimationFrame(() => sideClose.value?.focus())
    })
    return
  }
  document.body.style.overflow = ''
})

onUnmounted(() => {
  setUnauthorizedHandler(null)
  setRefreshHandler(null)
  window.removeEventListener('keydown', onEscape)
  document.body.style.overflow = ''
  if (detailTimer) window.clearInterval(detailTimer)
  if (clockTimer) window.clearInterval(clockTimer)
})

function onEscape(event: KeyboardEvent) {
  if (event.key === 'Escape' && mobileSideOpen.value) mobileSideOpen.value = false
}

/** 一次流式回答。ask 与 retry 共用，保证「停止 / 重试」不会产生两套状态机。 */
async function runAnswer(text: string, index: number) {
  if (!session.value || asking.value) return
  asking.value = true
  // 注意：这是 messages 里的**同一个对象**，流式分片原地写进去，不 clone。
  const target = messages.value[index]
  beginAnswer(target)
  if (feedbackDraft.value?.index === index) {
    feedbackDraft.value = null
    feedbackReason.value = ''
  }
  // 先把「正在回答」这一版落盘：刷新时至少知道问过什么、答案还没来（round46 票 192）。
  persistChat()

  const controller = new AbortController()
  inFlight.value = controller
  const result = await streamAnswer(
    session.value.token,
    text,
    chatStore.conversation.value,
    (chunk) => {
      target.text += chunk
    },
    (step) => {
      appendAgentStep(target, step)
    },
    controller.signal,
  )
  asking.value = false
  inFlight.value = null
  target.pending = false

  const ticketId = settleAnswer(target, {
    status: result.status,
    failureText: result.status === 200 ? undefined : describe(result, ''),
    body: result.body as {
      answerId?: string
      ticketId: string | null
      citationDetails: CitationDetail[]
      fallbackReason: string | null
    },
  })
  if (ticketId) {
    await refreshTickets()
  }
  persistChat()
}

async function ask() {
  const text = query.value.trim()
  if (!session.value || asking.value || !text) return
  query.value = ''
  if (!chatStore.conversation.value) chatStore.conversation.value = `buyer-${Date.now()}`
  messages.value.push({ role: 'user', text })
  const index = messages.value.push({
    role: 'assistant',
    text: '',
    pending: true,
    retryQuery: text,
    // 会话 ID 跟着这条回答走（round45 票 191）：点踩要回指**这一次**回答，
    // 而不是页面级「最后一次问」——一次打开里可能已经问了好几轮。
    conversationId: chatStore.conversation.value,
  }) - 1
  await runAnswer(text, index)
}

/** 「转人工」快捷入口：复用同一条提问链路，不新增后端动作。 */
function askHandoff() {
  if (!session.value || asking.value) return
  query.value = '转人工'
  void ask()
}

function stopAnswer() {
  inFlight.value?.abort()
}

/** 「有用 / 没用」的入口。赞直接投；踩先展开原因框——原因正是复核人要读的那句话。 */
function rateMessage(index: number, verdict: 'UP' | 'DOWN') {
  const target = messages.value[index]
  if (!target || target.role !== 'assistant' || target.pending || target.failed || target.stopped) return
  if (target.feedback || feedbackInFlight.value) return
  feedbackDraft.value = { index, verdict }
  feedbackReason.value = ''
  if (verdict === 'UP') void submitFeedback()
}

function cancelFeedback() {
  if (feedbackInFlight.value) return
  feedbackDraft.value = null
  feedbackReason.value = ''
}

/**
 * 投出这一票。
 *
 * <p>失败不吞：把下游那句话写在消息下面、把状态退回「未评」，用户可以再点一次。
 * 成功后才把 `feedback` 写进消息对象——先写再发会让失败看起来像成功。
 *
 * <p>HTTP 2xx 不算成功：biz-mock 不可达时网关照样回 200，但 `feedbackId` 是 null，
 * 这一票并没有落库。只有 `settleFeedback` 判定已落库才进入 `done` 并清草稿；
 * 否则保留草稿与当前选择，显示「反馈未送达，请重试」。
 */
async function submitFeedback() {
  const pending = feedbackDraft.value
  if (!pending || !session.value || feedbackInFlight.value) return
  const target = messages.value[pending.index]
  if (!target?.conversationId) return
  feedbackInFlight.value = true
  target.feedbackError = ''
  target.feedbackState = 'sending'
  const result = await answerFeedback(
    session.value.token,
    target.conversationId,
    pending.verdict,
    feedbackReason.value.trim(),
  )
  feedbackInFlight.value = false
  if (settleFeedback(target, pending, result, describe(result, '反馈没发出去，可以再试一次'))) {
    return
  }
  feedbackDraft.value = null
  feedbackReason.value = ''
  // 票已投：刷新后回执和回指会话都还在（round46 票 192）。
  persistChat()
}

async function retry(index: number) {
  const target = messages.value[index]
  if (!target?.retryQuery || asking.value) return
  await runAnswer(target.retryQuery, index)
}

onMounted(() => {
  setUnauthorizedHandler(onUnauthorized)
  setRefreshHandler(renewSession)
  window.addEventListener('keydown', onEscape)
  if (session.value) {
    void refreshTickets()
    void refreshOrders()
    void loadStoreInfo()
  } else if (STORE_CODE && AUTO_GUEST) {
    void enterAsGuest()
  } else {
    showLogin.value = !STORE_CODE
  }
  now.value = Date.now()
  clockTimer = window.setInterval(() => {
    now.value = Date.now()
  }, 30_000)
})

/**
 * 读回本标签页的登录态。
 *
 * <p>round45 票 191：**店铺码来自 URL，会话也记着自己属于哪家店**。两者不一致时必须丢弃，
 * 否则同一标签页从 A 店跳到 B 店会沿用 A 店的令牌——令牌是真的，只是店不对：店卡、快捷问题
 * 与助手回答会分裂成三家店（首页四个店铺链接就是按这个路径点的）。
 *
 * <p>round49 票 210：没有店铺码时不再沿用旧身份。直接打开 `/buyer/` 会走「缺少店铺码」/
 * 游客态；旧存档必须删掉，否则页面虽然没显示登录门，后续请求仍会带着上一家店的令牌。
 * 判断本身在 `lib/session.ts`，这里只负责按 `discard` 删键。
 */
function readStoredSession(): Session | null {
  const { session: restored, discard } = restoreSession(sessionStorage.getItem(STORAGE_KEY), STORE_CODE)
  if (discard) sessionStorage.removeItem(STORAGE_KEY)
  return restored
}

function clearStoredSession() {
  sessionStorage.removeItem(STORAGE_KEY)
}

/**
 * 写回本标签页的对话；配额不足或隐私模式写不进去时静默放弃，不打断对话。
 * B9-A：载荷带上当前账号的 `customerId`，由 `createChatStore()` 统一写入。
 */
function persistChat() {
  chatStore.persist()
}
</script>

<template>
  <main class="wrap">
    <TopBar
      :demo-mode="demoMode"
      :guest-mode="guestMode"
      :has-session="!!session"
      :who="who"
      :store-label="storeLabel"
      :activity-count="orders.length + tickets.length"
      @sign-out="signOut"
      @open-password="showPassword = true"
      @open-activity="mobileSideOpen = true"
    />

    <PasswordDialog
      v-if="showPassword && session?.accountId"
      :token="session.token"
      @close="showPassword = false"
      @changed="onPasswordChanged"
    />

    <StoreCard v-if="session" :label="storeLabel" :business="storeBusiness" :guarantees="storeGuarantees" />

    <template v-if="!session">
      <LoginGate
        v-model:username="username"
        v-model:password="password"
        v-model:show-login="showLogin"
        :store-label="storeLabel"
        :demo-loading="demoLoading"
        :has-store-code="!!STORE_CODE"
        :auto-guest="AUTO_GUEST"
        :guest-error="guestError"
        :login-error="loginError"
        @demo-enter="enterAsDemoBuyer"
        @submit="doLogin"
      />
    </template>

    <template v-else>
      <div class="buyer-layout">
        <div ref="buyerMain" class="buyer-main">
          <section class="chat-card">
            <template v-if="!messages.length">
              <header class="chat-top">
                <span class="live-dot" aria-hidden="true"></span>
                <strong>在线客服</strong>
                <span>· {{ storeLabel }}</span>
                <button class="link chat-session" type="button" @click="showSession = true">会话详情</button>
              </header>
              <div class="welcome">
                <div class="welcome-head">
                  <h1>有什么可以帮你？</h1>
                  <p class="welcome-lede">
                    我会先查店铺规则和订单；需要人工时直接转，不让你重复描述。
                  </p>
                </div>
                <div class="help-chips" aria-label="常见问题分类">
                  <button
                    v-for="category in HELP_CATEGORIES"
                    :key="category.key"
                    type="button"
                    class="help-chip"
                    :disabled="asking"
                    @click="askQuick(category.questions[0])"
                  >
                    {{ category.title }}
                  </button>
                </div>
                <div class="help-grid" aria-label="常见问题">
                  <article v-for="category in HELP_CATEGORIES" :key="category.key" class="help-card">
                    <header class="help-head">
                      <h2>{{ category.title }}</h2>
                      <p>{{ category.hint }}</p>
                    </header>
                    <div class="help-questions">
                      <button
                        v-for="q in category.questions"
                        :key="q"
                        type="button"
                        class="quick-row"
                        :disabled="asking"
                        @click="askQuick(q)"
                      >
                        <span class="quick-text">{{ q }}</span>
                        <span class="quick-arrow" aria-hidden="true">→</span>
                      </button>
                    </div>
                  </article>
                </div>
                <div class="welcome-foot-row">
                  <p class="welcome-foot">回答会附上店铺政策依据；办理类问题会先核验订单归属。</p>
                  <p class="welcome-foot">直接说「转人工」，会生成可追踪的工单号。</p>
                </div>
              </div>
            </template>

            <ChatThread
              v-else
              v-model:feedback-reason="feedbackReason"
              :messages="messages"
              :auth-token="session?.token ?? ''"
              :asking="asking"
              :store-label="storeLabel"
              :order-no="orderContextNo"
              :feedback-draft="feedbackDraft"
              :feedback-in-flight="feedbackInFlight"
              @retry="retry"
              @rate="rateMessage"
              @submit-feedback="submitFeedback"
              @cancel-feedback="cancelFeedback"
              @open-session="showSession = true"
              @handoff="askHandoff"
            >
              <div class="chat-intro">
                <h1>有什么可以帮你？</h1>
                <p>我会先查店铺规则和订单；需要人工时直接转，不让你重复描述。</p>
                <div class="help-chips">
                  <button
                    v-for="category in HELP_CATEGORIES"
                    :key="category.key"
                    type="button"
                    class="help-chip"
                    :disabled="asking"
                    @click="askQuick(category.questions[0])"
                  >
                    {{ category.title }}
                  </button>
                </div>
              </div>
            </ChatThread>
          </section>

          <Composer v-model:query="query" :asking="asking" @submit="ask" @stop="stopAnswer" />
        </div>

        <button
          v-if="mobileSideOpen"
          class="drawer-scrim"
          type="button"
          aria-label="关闭订单与进度"
          @click="mobileSideOpen = false"
        ></button>
        <aside class="buyer-side" :class="{ open: mobileSideOpen }" @keydown.esc="mobileSideOpen = false">
          <div class="side-drawer-head">
            <div>
              <strong>订单与进度</strong>
              <span>本次会话的上下文</span>
            </div>
            <button ref="sideClose" class="ghost" type="button" @click="mobileSideOpen = false">关闭</button>
          </div>
          <SideActivity
            v-model:side-tab="sideTab"
            v-model:show-all-orders="showAllOrders"
            v-model:show-all-tickets="showAllTickets"
            :orders="orders"
            :tickets="tickets"
            :orders-loading="ordersLoading"
            :tickets-loading="ticketsLoading"
            :order-error="orderError"
            :ticket-error="ticketError"
            :now="now"
            :expanded-order-no="expandedOrderNo"
            :order-detail="orderDetail"
            :order-logistics="orderLogistics"
            :order-detail-loading="orderDetailLoading"
            :order-detail-error="orderDetailError"
            :order-context-no="orderContextNo"
            @refresh-orders="refreshOrders"
            @refresh-tickets="refreshTickets"
            @toggle-order="toggleOrder"
            @ask-order="askOrder"
            @open-ticket="openTicket"
            @open-session="showSession = true"
          />
          <ServiceCard />
        </aside>
      </div>
    </template>

    <TicketDrawer
      v-if="selectedTicket"
      :ticket="selectedTicket"
      :detail-loading="detailLoading"
      :detail-error="detailError"
      :progress-note="progressNote"
      :now="now"
      @close="closeTicket"
      @refresh="loadTicketDetail()"
    />

    <SessionDrawer
      v-if="showSession"
      :conversation-id="conversationId"
      :buyer-name="who"
      :store-label="storeLabel"
      @close="showSession = false"
    />
  </main>
</template>

<style scoped>
.wrap {
  max-width: 1320px;
  margin: 0 auto;
  padding: 0 24px 24px;
  min-height: 100dvh;
  display: flex;
  flex-direction: column;
}
.buyer-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 384px;
  gap: 16px;
  align-items: stretch;
  flex: 1;
  min-height: 0;
}
.buyer-main {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 12px;
  height: calc(100dvh - 212px);
  min-height: 540px;
}
.chat-card {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
}
.chat-top {
  flex: none;
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 12px 20px 0;
  color: var(--ink-3);
  font-size: 12px;
}
.chat-top strong { color: var(--ink); font-weight: 500; }
.live-dot {
  width: 6px; height: 6px; border-radius: 50%; background: var(--teal);
  box-shadow: 0 0 0 3px var(--teal-soft);
}
.chat-session { margin-left: auto; font-size: 11px; }
.chat-intro {
  flex: none;
  padding: 14px 22px 0;
  border-bottom: 1px solid var(--line-2);
}
.chat-intro h1 {
  margin: 0 0 5px;
  font-family: var(--serif);
  font-size: 27px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -.01em;
}
.chat-intro p { margin: 0; color: var(--ink-2); font-size: 12px; }
.chat-intro .help-chips { margin: 11px 0 13px; }
.help-chips { display: flex; flex-wrap: wrap; gap: 8px; }
.help-chip {
  min-height: 28px;
  padding: 3px 12px;
  border: 1px solid var(--teal-line-2);
  border-radius: var(--radius-full);
  background: var(--teal-wash);
  color: var(--teal-ink);
  font-size: 11px;
  font-weight: 500;
}
.help-chip:hover:not(:disabled) { background: var(--teal-soft); border-color: var(--teal-line); }
.buyer-side {
  position: sticky;
  top: 72px;
  display: grid;
  gap: 12px;
  align-content: start;
  max-height: calc(100dvh - 84px);
  overflow-y: auto;
  padding-right: 1px;
}
.welcome {
  padding: 12px 22px 18px;
  flex: 1;
  display: flex;
  flex-direction: column;
  justify-content: flex-start;
  overflow-y: auto;
}
.welcome-head { margin-bottom: 2px; }
.welcome h1 {
  margin: 0 0 6px;
  font-family: var(--serif);
  font-size: 27px;
  font-weight: 600;
  line-height: 1.25;
  letter-spacing: -0.01em;
}
.welcome p { margin: 0; color: var(--ink-2); }
.welcome-lede { max-width: 620px; line-height: 1.65; font-size: 12px; }
.welcome .help-chips { margin: 12px 0 18px; }

.help-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 16px;
}
.help-card {
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel-2);
  padding: 11px 14px 8px;
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.help-head {
  display: block;
  padding-bottom: 6px;
  border-bottom: 1px solid var(--line-2);
}
.help-head h2 {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  letter-spacing: -0.01em;
}
.help-head p {
  margin: 2px 0 0;
  color: var(--ink-3);
  font-size: 11px;
  line-height: 1.45;
}
.help-questions { display: grid; }
.quick-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 18px;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 36px;
  padding: 7px 2px;
  border: none;
  border-bottom: 1px solid var(--line-2);
  border-radius: 0;
  background: none;
  text-align: left;
  font-size: 12px;
  color: var(--ink-2);
}
.help-questions .quick-row:last-child { border-bottom: none; }
.quick-row:hover:not(:disabled) {
  color: var(--ink);
  background: var(--panel-2);
}
.quick-text { overflow-wrap: anywhere; }
.quick-arrow {
  color: var(--ink-3);
  transition: transform var(--dur-1) var(--ease), color var(--dur-1) var(--ease);
}
.quick-row:hover:not(:disabled) .quick-arrow {
  color: var(--teal);
  transform: translateX(2px);
}
.welcome-foot-row {
  display: flex;
  flex-wrap: wrap;
  gap: 5px 20px;
  border-top: 1px solid var(--line);
  padding-top: 11px;
}
.welcome-foot {
  color: var(--ink-3);
  font-size: 11px;
}
.drawer-scrim,
.side-drawer-head {
  display: none;
}

@media (max-width: 960px) {
  .buyer-layout { grid-template-columns: 1fr; min-height: 0; }
  .buyer-side {
    position: fixed;
    inset: 0 0 0 auto;
    z-index: 40;
    width: min(390px, 94vw);
    box-sizing: border-box;
    max-height: none;
    padding: 24px;
    background: var(--bg);
    border-left: 1px solid var(--line);
    box-shadow: var(--shadow-3);
    overflow-y: auto;
    transform: translateX(105%);
    visibility: hidden;
    transition: transform var(--dur-2) var(--ease), visibility var(--dur-2) var(--ease);
  }
  .buyer-side.open { transform: none; visibility: visible; }
  .side-drawer-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 2px 2px 12px;
  }
  .side-drawer-head strong {
    display: block;
    font-family: var(--serif);
    font-size: 18px;
    font-weight: 600;
  }
  .side-drawer-head span {
    display: block;
    margin-top: 2px;
    color: var(--ink-3);
    font-size: 12px;
  }
  .drawer-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 35;
    margin: 0;
    padding: 0;
    border: none;
    border-radius: 0;
    background: rgba(30, 33, 31, 0.34);
  }
  .buyer-main { height: auto; min-height: 0; }
  .chat-card { min-height: 620px; }
  .welcome { padding: 28px 24px; overflow: visible; }
}

@media (max-width: 640px) {
  .wrap { padding: 0 12px 16px; }
  .welcome { padding: 24px; }
  .welcome h1 { font-size: 26px; }
  .welcome-head { margin-bottom: 20px; }
  .help-grid { grid-template-columns: 1fr; }
  .chat-intro { padding: 12px 16px 0; }
  .chat-intro h1 { font-size: 23px; }
  .buyer-layout { gap: 16px; }
  .buyer-side { width: 100%; border-left: none; }
}
</style>

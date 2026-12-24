<script setup lang="ts">
/**
 * 坐席工作台（UX-04）：队列 + 工单详情 + 动作，一次只处理一张单。
 *
 * <p>保留三条旧口径：
 * 1. 失败不冻结——读不到就写清「读不到 + 为什么」；
 * 2. 动作防连点——一次只允许一个动作在飞；
 * 3. 署名取自登录令牌，页面不能改。
 *
 * <p>round44 票 188 的拆分边界：**状态、副作用与视图切换的全部逻辑都在这个文件里**。
 * 子组件只画与发事件；SSE 流、`Notification` 权限、`AudioContext`、push 订阅、
 * service worker 消息都留在这里，因为它们各只有一份。
 */
import { computed, onMounted, onUnmounted, ref, watch, type Ref } from 'vue'
import {
  channelPushPublicKey,
  claimTicket,
  rejectCopilotDraft,
  deleteConversationMemory,
  demoLogin,
  describe,
  describeKnowledge,
  feedbackReviewQueue,
  fileRevision,
  getConversationMemory,
  getKnowledgeUpload,
  listChannelConversations,
  listChannels,
  listKnowledgeRevisions,
  listKnowledgeUploads,
  listPendingRefunds,
  listTickets,
  markConversationRead,
  publishRevision,
  publishKnowledgeUpload,
  rejectRevision,
  retryRevision,
  releaseConversation,
  replyConversation,
  reviewFeedback,
  rollbackKnowledgeUpload,
  streamChannelConversations,
  subscribeChannelPush,
  takeoverConversation,
  traceKnowledgeUpload,
  unsubscribeChannelPush,
  uploadKnowledgeFile,
  login,
  listStaff,
  saveFeishu,
  testFeishu,
  testWebhook,
  messageOf,
  operationsSummary,
  probeOperationsBoundary,
  qualityReport,
  releaseTicket,
  resolveTicket,
  reviewRefund,
  type ApiResult,
  type ChannelConnection,
  type ChannelConversation,
  type ChannelProbe,
  type ChannelSaveResult,
  type CopilotSuggestion,
  type ConversationMemory,
  type WebhookProbeResult,
  type FeedbackItem,
  type KnowledgeRevision,
  type KnowledgeUploadBatch,
  type KnowledgeUploadOutcome,
  type KnowledgeUploadRequest,
  type KnowledgeUploadSummary,
  type KnowledgeUploadTrace,
  type OperationsSummary,
  type QualityReport,
  type RefundItem,
  type RevisionDraft,
  type Session,
} from './api'
import { logoutSession, refreshSession, setRefreshHandler, setUnauthorizedHandler } from 'frontend-shared'
import { type Ticket, type StaffAccount } from './types'
import { entriesOf } from './lib/format'
import { countTickets, filterTickets } from './lib/queue'
import { handoffNote, replyNote } from './lib/channel'
import { canView, firstVisibleView, hasCapability, normalizeCapabilities } from './lib/nav'
import { DOMAINS, POLICY_INTENTS, SCOPES, type ChannelForm, type StatusFilter, type WorkspaceView } from './lib/ui'
import TopBar from './components/TopBar.vue'
import LoginCard, { createLoginSubmitGate } from './components/LoginCard.vue'
import SideNav from './components/SideNav.vue'
import QueueView from './components/QueueView.vue'
import ConversationsView from './components/ConversationsView.vue'
import RefundsView from './components/RefundsView.vue'
import ChannelsView from './components/ChannelsView.vue'
import QualityView from './components/QualityView.vue'
import StateBoardView from './components/StateBoardView.vue'
import OperationsView from './components/OperationsView.vue'
import StaffView from './components/StaffView.vue'
import ActivateAccountView from './components/ActivateAccountView.vue'
import KnowledgeView from './components/KnowledgeView.vue'
import KnowledgeUploadPanel from './components/KnowledgeUploadPanel.vue'
import ResolveDialog from './components/ResolveDialog.vue'
import RefundDialog from './components/RefundDialog.vue'
import RevisionConfirmDialog from './components/RevisionConfirmDialog.vue'
import PasswordDialog from './components/PasswordDialog.vue'
import FeedbackLayer, { type FeedbackNotice, type FeedbackTone } from './components/FeedbackLayer.vue'

const STORAGE_KEY = 'shoppilot.session'

const tenant = ref('T001')
const username = ref('agent')
const password = ref('')
const showLogin = ref(false)
const showPassword = ref(false)
const demoLoading = ref(false)
const loginLoading = ref(false)
const session = ref<Session | null>(readStoredSession())
const loginError = ref('')
const queue = ref<string>('ALL')
const statusFilter = ref<StatusFilter>('ALL')
const tickets = ref<Ticket[]>([])
/**
 * 最近一次「全部」队列读数（item 262 P1-1）。
 *
 * <p>渠道会话要靠现存工单做关联；切到某个筛选队列后 `tickets` 只剩子集，
 * 这里保留完整读数，避免会话页误判「没有关联工单」。不额外发请求。
 */
const allTickets = ref<Ticket[]>([])
const loadError = ref('')
const loading = ref(false)
const actionNote = ref('')
const actionError = ref('')
const inFlight = ref<string>('')
const selectedId = ref('')
const now = ref(Date.now())

const resolveTarget = ref<Ticket | null>(null)
const resolveNote = ref('')
const resolveError = ref('')

const refunds = ref<RefundItem[]>([])
const refundError = ref('')
const refundNote = ref('')
const refundInFlight = ref<number>(0)
const refundTarget = ref<RefundItem | null>(null)
const refundDecision = ref<'APPROVE' | 'REJECT'>('APPROVE')
const refundDialogNote = ref('')
const refundDialogError = ref('')
const lastRefundReceipt = ref<{
  refundId: number
  orderNo: string
  amountFen: number
  decision: 'APPROVE' | 'REJECT'
  note: string
} | null>(null)

const WORKSPACE_VIEWS: readonly WorkspaceView[] = [
  'queue',
  'refunds',
  'quality',
  'channels',
  'conversations',
  'knowledge',
  'operations',
  'staff',
  'activation',
]
const requestedView = (() => {
  const raw = new URLSearchParams(window.location.search).get('view')
  return raw && (WORKSPACE_VIEWS as readonly string[]).includes(raw) ? raw as WorkspaceView : null
})()
/** 状态板（契约第 8 页）：`?board=state` 或 `?view=state` 直接进入一板两态。 */
const stateBoardMode = (() => {
  const params = new URLSearchParams(window.location.search)
  return params.get('board') === 'state' || params.get('view') === 'state'
})()
const boardDenial = ref<{ status: number; code: string; message: string } | null>(null)
const boardChecking = ref(false)

// ADR 0073：工作台是三视图控制台；质量视图只读，不做任何干预动作。
const view = ref<WorkspaceView>(requestedView ?? 'queue')
const staff = ref<StaffAccount[]>([])
const staffLoading = ref(false)
const staffError = ref('')

const conversations = ref<ChannelConversation[]>([])
const conversationLoading = ref(false)
const conversationError = ref('')
const conversationNote = ref('')
const conversationInFlight = ref('')
const selectedConversationId = ref('')
const conversationReply = ref('')
const conversationMemory = ref<ConversationMemory | null>(null)
const conversationMemoryLoading = ref(false)
const conversationMemoryError = ref('')
const conversationMemoryNote = ref('')
const conversationMemoryDeleting = ref(false)
const conversationCopilot = ref<CopilotSuggestion | null>(null)
const conversationCopilotNote = ref('')
let conversationMemoryRequest = 0
const selectedConversation = computed(() =>
  conversations.value.find((c) => c.conversationId === selectedConversationId.value) ?? null,
)
const conversationUnread = computed(() =>
  conversations.value.reduce((sum, c) => sum + (c.unread ?? 0), 0),
)
let conversationStreamAbort: AbortController | null = null
let conversationRetry = 0

const channel = ref<ChannelConnection | null>(null)
const channelLoading = ref(false)
const channelError = ref('')
const channelNote = ref('')
const channelSaving = ref(false)
const channelTesting = ref(false)
const channelProbe = ref<ChannelProbe | null>(null)
const webhookTesting = ref(false)
const webhookProbe = ref<WebhookProbeResult | null>(null)
const channelForm = ref<ChannelForm>({
  enabled: true,
  appId: '',
  appSecret: '',
  tenant: 'T001',
  customer: 'C001',
  identityFile: '',
})

const NOTIFY_KEY = 'shoppilot.channel.notify'
const notificationsEnabled = ref(
  localStorage.getItem(NOTIFY_KEY) === '1' &&
    typeof window !== 'undefined' &&
    'Notification' in window &&
    Notification.permission === 'granted',
)
const notificationError = ref('')
const SOUND_KEY = 'shoppilot.channel.sound'
const soundEnabled = ref(localStorage.getItem(SOUND_KEY) === '1')
let audioContext: AudioContext | null = null
const pushSubscribed = ref(false)
let serviceWorkerRegistration: ServiceWorkerRegistration | null = null
let pendingConversation = new URLSearchParams(window.location.search).get('conversation') ?? ''
const quality = ref<QualityReport | null>(null)
const qualityLoading = ref(false)
const qualityError = ref('')
const operations = ref<OperationsSummary | null>(null)
const operationsLoading = ref(false)
const operationsError = ref('')

// ── 知识飞轮（round44 票 190；round46 票 194 改为服务端真源）────────────────
// `feedback` 是待复核（PENDING）；`reviewedFeedback` 是已复核、还能附稿的（REVIEWED）。
// round46 之前后者只是会话内副本，刷新即失联；现在刷新时按 `status=REVIEWED` 从服务端取回，
// 并用已有修订稿把「已经附过稿的」滤掉，避免同一反馈重复出现在可附稿列表里。
const feedback = ref<FeedbackItem[]>([])
const feedbackLoading = ref(false)
const feedbackError = ref('')
const reviewedFeedback = ref<FeedbackItem[]>([])
/**
 * 服务端 REVIEWED 反馈的总数（round47 票 197）：五步条的「人工复核」用它，
 * 不用 `reviewedFeedback.length`——附稿会把后者从列表里移走，但复核事实没有消失。
 */
const reviewedTotal = ref(0)
const revisions = ref<KnowledgeRevision[]>([])
const revisionsLoading = ref(false)
const revisionsError = ref('')
/**
 * 本会话里由当前账号发布成功的修订 id（B7-A）。
 *
 * <p>`RevisionView` 没有 actor，所以「当前账号」只能记在本地：发布成功后登记，
 * 列表刷新不影响；登出或换号（`signOut` / `acceptSession`）清空，刷新页面也重新开始。
 * 不按 `publishedAt` 反推——那会把历史上别人发布的修订署成当前账号。
 */
const publishedIds = ref<string[]>([])
const draftFeedbackId = ref('')
const draft = ref<RevisionDraft>(emptyDraft())
const kbNote = ref('')
const kbError = ref('')
const knowledgeUploads = ref<KnowledgeUploadSummary[]>([])
const knowledgeUploadLoading = ref(false)
const knowledgeUploadDetail = ref<KnowledgeUploadBatch | null>(null)
const knowledgeUploadDetailLoading = ref(false)
const selectedKnowledgeUploadId = ref('')
const knowledgeUploadTrace = ref<KnowledgeUploadTrace | null>(null)
/** 从工单「去复核这条反馈」跳转时要定位的 id（B13）；`locateSeq` 让同一 id 可重复触发。 */
const locateFeedbackId = ref('')
const locateSeq = ref(0)
/**
 * 发布/驳回的二次确认框（B13）。非空只表示框开着，调 API 仍要等 `confirmRevisionAction`；
 * `revisionActionError` 留在框内，成功才关闭。
 */
const revisionAction = ref<{ kind: 'publish' | 'reject'; revisionId: string } | null>(null)
const revisionActionError = ref('')

function clearKnowledgeUploadState() {
  knowledgeUploads.value = []
  knowledgeUploadLoading.value = false
  knowledgeUploadDetail.value = null
  knowledgeUploadDetailLoading.value = false
  selectedKnowledgeUploadId.value = ''
  knowledgeUploadTrace.value = null
}

/**
 * 统一反馈层（S1）：六视图的动作结果不再画在页面流里。
 * 每个来源固定一个 id，新文案覆盖旧文案；空串表示该来源已清空。
 */
const notices = ref<FeedbackNotice[]>([])

function upsertNotice(id: string, tone: FeedbackTone, message: string) {
  const index = notices.value.findIndex((notice) => notice.id === id)
  if (index >= 0) {
    if (notices.value[index].tone === tone && notices.value[index].message === message) return
    notices.value[index] = { id, tone, message }
    return
  }
  notices.value.push({ id, tone, message })
}

function dismissNotice(id: string) {
  const index = notices.value.findIndex((notice) => notice.id === id)
  if (index >= 0) notices.value.splice(index, 1)
}

function bindFeedback(id: string, tone: FeedbackTone, source: Ref<string>) {
  watch(source, (message) => {
    if (!message) {
      dismissNotice(id)
      return
    }
    upsertNotice(id, tone, message)
  })
}

function bindProbe<T extends { ok: boolean; message: string }>(id: string, source: Ref<T | null>) {
  watch(source, (probe) => {
    if (!probe?.message) {
      dismissNotice(id)
      return
    }
    upsertNotice(id, probe.ok ? 'success' : 'error', probe.message)
  })
}

bindFeedback('queue:load', 'error', loadError)
bindFeedback('queue:action:error', 'error', actionError)
bindFeedback('queue:action:success', 'success', actionNote)
bindFeedback('refunds:load', 'error', refundError)
bindFeedback('refunds:action:success', 'success', refundNote)
bindFeedback('knowledge:feedback-load', 'error', feedbackError)
bindFeedback('knowledge:revisions-load', 'error', revisionsError)
bindFeedback('knowledge:action:error', 'error', kbError)
bindFeedback('knowledge:action:success', 'success', kbNote)
bindFeedback('conversations:notification', 'error', notificationError)
bindFeedback('conversations:action:error', 'error', conversationError)
bindFeedback('conversations:action:success', 'success', conversationNote)
bindFeedback('channels:action:error', 'error', channelError)
bindFeedback('channels:action:success', 'success', channelNote)
bindFeedback('quality:load', 'error', qualityError)
bindProbe('channels:probe', channelProbe)
bindProbe('channels:webhook-probe', webhookProbe)

let timer = 0

// ── 队列自动刷新（B8-A）─────────────────────────────────────────────────────
// 30–60s 的周期由 `QUEUE_REFRESH_MS` 单点决定；SideNav 的文案也从这里取值，
// 避免「写着自动刷新、实际只有手动入口」再次发生。
const QUEUE_REFRESH_MS = 40_000
let queueTimer = 0
let queuePollInFlight = false
let queuePollingBound = false

/** 轮询只对「有 tickets 能力」的会话有意义；登出或能力被收回后必须停。 */
function canPollQueue(): boolean {
  return !!session.value && hasCapability(session.value.capabilities, 'tickets')
}

function stopQueuePolling(): void {
  if (!queueTimer) return
  window.clearInterval(queueTimer)
  queueTimer = 0
}

/** 先停再起：任何调用路径都只留一个定时器，不会叠加。 */
function scheduleQueuePolling(): void {
  stopQueuePolling()
  if (!canPollQueue() || document.hidden) return
  queueTimer = window.setInterval(() => {
    void pollQueue()
  }, QUEUE_REFRESH_MS)
}

function startQueuePolling(): void {
  if (!queuePollingBound) {
    document.addEventListener('visibilitychange', onVisibilityChange)
    queuePollingBound = true
  }
  scheduleQueuePolling()
}

/**
 * 可见性切换：隐藏时只停表，回来时立刻补一次并恢复周期。
 * 立即补一次是必要的——隐藏期间可能转入了新工单，等一个完整周期才看到太慢。
 */
function onVisibilityChange(): void {
  if (!canPollQueue()) {
    stopQueuePolling()
    return
  }
  if (document.hidden) {
    stopQueuePolling()
    return
  }
  void pollQueue()
  scheduleQueuePolling()
}

/**
 * 一次轮询。
 *
 * <p>单飞：上一轮没回来（慢网/断网）就跳过这一拍，不在途叠请求。
 * `silent` 不点亮 `loading`，避免每 40s 把列表换成「正在读取队列…」；
 * `preserveOnError` 让失败只落一条非阻塞提示，旧列表与选中单原样保留。
 */
async function pollQueue(): Promise<void> {
  if (!canPollQueue() || document.hidden) return
  if (queuePollInFlight || loading.value) return
  queuePollInFlight = true
  try {
    await refresh({ silent: true, preserveOnError: true })
  } finally {
    queuePollInFlight = false
  }
}

/** 顶栏只展示产品化身份：优先账号展示名，内部账号名不上屏。 */
const who = computed(() => session.value?.displayName?.trim() ?? '')

const counts = computed(() => countTickets(tickets.value, now.value))

const filtered = computed(() => filterTickets(tickets.value, statusFilter.value, now.value))

/** 详情只从**当前筛选结果**里取（round47 票 197）：筛到空档时不能继续展示上一张单。 */
const selected = computed(() => filtered.value.find((ticket) => ticket.id === selectedId.value) ?? null)

/** 退款审批工单：退款队列靠 `payload.refundId` 与它们对上（票 189）。 */
const refundTickets = computed(() => tickets.value.filter((ticket) => ticket.source === 'REFUND_APPROVAL'))

const blockedReasonEntries = computed(() => entriesOf(quality.value?.handoff.blockedByReason))
const auditActionEntries = computed(() => entriesOf(quality.value?.audit.actions))
const handoffContextLossCount = computed(() =>
  (quality.value?.friction.handoffContextLosses ?? []).reduce((sum, row) => sum + (Number(row.count) || 0), 0),
)

/** 知识视图的待办：待复核 + 待发布。侧栏徽标据此显示，不用另跑一次请求。 */
const knowledgeTodo = computed(
  () => feedback.value.length + revisions.value.filter((revision) => revision.status === 'DRAFT').length,
)

const VIEW_LABEL: Record<WorkspaceView, string> = {
  queue: '工单队列',
  conversations: '渠道会话',
  refunds: '退款审核',
  knowledge: '知识飞轮',
  quality: '编排质量',
  channels: '渠道连接',
  operations: '运营',
  staff: '员工与坐席',
  activation: '激活账号',
}

/** 当前视图是否在会话能力内；不在时主区显示明确的 403 状态，而不是空白页。 */
const currentViewAllowed = computed(
  () => !session.value || canView(session.value.capabilities, view.value),
)

const accessDeniedMessage = computed(() => {
  if (!session.value) return ''
  if (session.value.capabilities.length === 0) {
    return '这个账号没有坐席权限。请退出后使用坐席或管理员账号登录。'
  }
  if (view.value === 'channels') {
    return '渠道连接只对管理员开放；当前账号是坐席。'
  }
  if (view.value === 'operations') {
    return '运营视图只对管理员开放；入口按后端 capabilities 渲染，真正的边界在后端校验。'
  }
  return '当前账号没有访问这个功能的权限。'
})

const submitLogin = createLoginSubmitGate((busy) => {
  loginLoading.value = busy
})

async function doLogin() {
  await submitLogin(async () => {
    loginError.value = ''
    const result = await login(tenant.value.trim(), username.value.trim(), password.value)
    if (result.status !== 200) {
      loginError.value = result.status === 0
        ? (messageOf(result.body) ?? '网关不可达')
        : (messageOf(result.body) ?? `登录失败（HTTP ${result.status}）`)
      session.value = null
      clearStoredSession()
      return
    }
    await acceptSession(result.body as Session)
  })
}

async function doDemoLogin(role: 'agent' | 'admin') {
  loginError.value = ''
  demoLoading.value = true
  const result = await demoLogin(tenant.value.trim(), role)
  demoLoading.value = false
  if (result.status !== 200) {
    loginError.value = result.status === 404
      ? '当前部署不提供一键体验登录，请用坐席账号进入'
      : (messageOf(result.body) ?? `一键登录失败（HTTP ${result.status}）`)
    return
  }
  await acceptSession(result.body as Session)
}

async function acceptSession(logged: Session) {
  // 换号即换人：上一位账号的发布标记绝不能带到新会话里（同一账号重新登录也不恢复）。
  publishedIds.value = []
  clearKnowledgeUploadState()
  const normalized: Session = {
    ...logged,
    capabilities: normalizeCapabilities(logged.capabilities, logged.role),
  }
  session.value = normalized
  password.value = ''
  showLogin.value = false
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(normalized))
  if (!canView(normalized.capabilities, view.value) && !requestedView) {
    view.value = firstVisibleView(normalized.capabilities) ?? 'queue'
  }
  const tasks: Promise<unknown>[] = []
  if (hasCapability(normalized.capabilities, 'tickets')) tasks.push(refresh())
  if (hasCapability(normalized.capabilities, 'refunds')) tasks.push(refreshRefunds())
  if (hasCapability(normalized.capabilities, 'conversations')) {
    startConversationStream()
    tasks.push(refreshConversations())
  }
  if (hasCapability(normalized.capabilities, 'knowledge')) tasks.push(refreshKnowledge())
  if (hasCapability(normalized.capabilities, 'staff')) tasks.push(refreshStaff())
  await Promise.all(tasks)
  // 新会话按最新能力决定轮询：登录即有 tickets 才开始，换到无 tickets 的账号就停。
  if (canPollQueue()) startQueuePolling()
  else stopQueuePolling()
}

/**
 * 会话失效（round47 票 195）：带令牌的请求收到 401 时停渠道流、清工作台、回登录卡。
 *
 * <p>工作台没有「本标签页对话」可保留，清空与主动退出同口径；原因写成登录卡上的
 * `loginError`，不让用户面对一张没有解释的登录表单。
 */
function onUnauthorized() {
  signOut()
  loginError.value = '登录已失效，请重新登录'
}

/**
 * 401 单飞刷新（round56 票 224 / ADR 0086）：refresh 只走 HttpOnly Cookie。
 * 成功后把新 access 写回会话；能力（capabilities）按服务端最新角色重算。
 */
async function renewSession(): Promise<string | null> {
  const result = await refreshSession()
  if (result.status !== 200 || !('token' in result.body) || !result.body.token || !session.value) return null
  const renewed = result.body
  const normalized: Session = {
    ...session.value,
    token: renewed.token,
    accountId: renewed.accountId ?? session.value.accountId,
    role: renewed.role ?? session.value.role,
    tenantId: renewed.tenantId ?? session.value.tenantId,
    displayName: renewed.displayName ?? session.value.displayName,
    capabilities: normalizeCapabilities(renewed.capabilities ?? session.value.capabilities, renewed.role),
  }
  session.value = normalized
  sessionStorage.setItem(STORAGE_KEY, JSON.stringify(normalized))
  // 续期会带回最新角色能力：失去 tickets 时立刻停表，重新获得时按最新能力起表。
  if (canPollQueue()) scheduleQueuePolling()
  else stopQueuePolling()
  return renewed.token
}

function onPasswordChanged() {
  showPassword.value = false
  signOut()
  loginError.value = '口令已更新，请用新口令重新登录'
}

function signOut() {
  stopQueuePolling()
  stopConversationStream()
  void logoutSession()
  session.value = null
  view.value = 'queue'
  loginError.value = ''
  clearStoredSession()
  conversations.value = []
  selectedConversationId.value = ''
  resetConversationMemory()
  tickets.value = []
  allTickets.value = []
  selectedId.value = ''
  loadError.value = ''
  actionNote.value = ''
  actionError.value = ''
  resolveTarget.value = null
  resolveNote.value = ''
  resolveError.value = ''
  refunds.value = []
  refundError.value = ''
  refundNote.value = ''
  refundTarget.value = null
  lastRefundReceipt.value = null
  channel.value = null
  channelError.value = ''
  channelNote.value = ''
  channelProbe.value = null
  webhookProbe.value = null
  quality.value = null
  qualityError.value = ''
  feedback.value = []
  feedbackError.value = ''
  reviewedFeedback.value = []
  reviewedTotal.value = 0
  revisions.value = []
  revisionsError.value = ''
  publishedIds.value = []
  draftFeedbackId.value = ''
  draft.value = emptyDraft()
  kbNote.value = ''
  kbError.value = ''
  clearKnowledgeUploadState()
  notices.value = []
}

interface RefreshOptions {
  /** 静默刷新：不点亮 `loading`，不把列表换成「正在读取队列…」。 */
  silent?: boolean
  /** 失败时保留当前列表与选中单，只留一条非阻塞提示（轮询用）。 */
  preserveOnError?: boolean
}

async function refresh(options: RefreshOptions = {}) {
  const { silent = false, preserveOnError = false } = options
  loadError.value = ''
  if (!session.value) {
    tickets.value = []
    loading.value = false
    return
  }
  if (!hasCapability(session.value.capabilities, 'tickets')) {
    tickets.value = []
    loading.value = false
    return
  }
  if (!silent) loading.value = true
  const result = await listTickets(queue.value, session.value)
  if (!silent) loading.value = false
  const failure = queueReadError(result)
  if (failure) {
    loadError.value = failure
    // 轮询失败是「这一拍没读到」，不是「队列空了」：旧列表与选中单必须留着。
    if (preserveOnError) return
    tickets.value = []
    return
  }
  tickets.value = result.body as Ticket[]
  if (queue.value === 'ALL') allTickets.value = tickets.value
  const keep = selectedId.value
  if (!keep || !filtered.value.some((ticket) => ticket.id === keep)) {
    selectedId.value = filtered.value[0]?.id ?? ''
  }
}

/** 把 `listTickets` 的失败翻成一句话；成功返回 null。口径与改动前逐字一致。 */
function queueReadError(result: ApiResult<Ticket[]>): string | null {
  if (result.status === 0) return messageOf(result.body) ?? '网关不可达'
  if (result.status === 401 || result.status === 403) return describe(result, '')
  if (!Array.isArray(result.body)) {
    return messageOf(result.body) ?? `队列读取失败（HTTP ${result.status}）`
  }
  return null
}

/** 换队列：先落值再拉数据，不依赖同一事件上两个处理器的先后顺序。 */
function changeQueue(next: string) {
  if (queue.value === next) return
  queue.value = next
  void refresh()
}

function setFilter(next: StatusFilter) {
  if (statusFilter.value === next) return
  statusFilter.value = next
  // 筛选切换后详情跟着走：当前单不在结果里就选第一条，结果为空则清空详情。
  const rows = filtered.value
  if (!rows.some((ticket) => ticket.id === selectedId.value)) {
    selectedId.value = rows[0]?.id ?? ''
  }
}

function selectTicket(id: string) {
  selectedId.value = id
}

async function run(ticket: Ticket, kind: 'claim' | 'release') {
  if (!session.value || inFlight.value) return
  inFlight.value = `${ticket.id}:${kind}`
  actionNote.value = ''
  actionError.value = ''
  const result = kind === 'claim'
    ? await claimTicket(ticket.id, session.value)
    : await releaseTicket(ticket.id, session.value)
  const message = describe(result, { claim: '已领取', release: '已释放' }[kind])
  if (result.status >= 200 && result.status < 300) {
    actionNote.value = message
  } else {
    actionError.value = message
  }
  inFlight.value = ''
  await refresh()
}

function openResolve(ticket: Ticket) {
  if (!session.value || inFlight.value) return
  // 产品规则（round47 票 197）：先领取再结单。后端状态机不变，这里挡住入口。
  if (!ticket.assignee) {
    actionError.value = '先领取这张工单，再处理完成'
    return
  }
  resolveTarget.value = ticket
  resolveNote.value = ''
  resolveError.value = ''
}

function closeResolve() {
  if (inFlight.value) return
  resolveTarget.value = null
  resolveNote.value = ''
  resolveError.value = ''
}

async function confirmResolve() {
  const ticket = resolveTarget.value
  if (!ticket || !session.value || inFlight.value) return
  const note = resolveNote.value.trim()
  if (!note) {
    resolveError.value = '请填写处理结论——它会随结果回流送到买家'
    return
  }
  inFlight.value = `${ticket.id}:resolve`
  actionNote.value = ''
  actionError.value = ''
  resolveError.value = ''
  const result = await resolveTicket(ticket.id, session.value, note)
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    resolveTarget.value = null
    resolveNote.value = ''
    actionNote.value = '已处理完成，结论会显示在买家工单详情'
    await refresh()
    return
  }
  resolveError.value = describe(result, '')
}

async function refreshOperations() {
  operationsError.value = ''
  if (!session.value) {
    operations.value = null
    return
  }
  if (!hasCapability(session.value.capabilities, 'operations')) {
    operations.value = null
    operationsLoading.value = false
    return
  }
  operationsLoading.value = true
  const result = await operationsSummary(session.value)
  operationsLoading.value = false
  if (result.status !== 200) {
    operationsError.value = describe(result, '')
    operations.value = null
    return
  }
  operations.value = result.body as OperationsSummary
}

async function refreshQuality() {
  qualityError.value = ''
  if (!session.value) {
    quality.value = null
    return
  }
  if (!hasCapability(session.value.capabilities, 'quality')) {
    quality.value = null
    qualityLoading.value = false
    return
  }
  qualityLoading.value = true
  const result = await qualityReport(session.value)
  qualityLoading.value = false
  if (result.status !== 200) {
    qualityError.value = describe(result, '')
    quality.value = null
    return
  }
  quality.value = result.body as QualityReport
}

/**
 * 附稿表单的初始值。
 *
 * <p>作用范围默认 `SHOP`：把店里的条款写成平台通用，是比「少写一点」更贵的错。
 */
function emptyDraft(): RevisionDraft {
  return { title: '', body: '', intent: POLICY_INTENTS[0], domain: DOMAINS[0], scope: SCOPES[0] }
}

async function refreshKnowledge() {
  if (!session.value || !hasCapability(session.value.capabilities, 'knowledge')) {
    feedback.value = []
    reviewedFeedback.value = []
    reviewedTotal.value = 0
    revisions.value = []
    clearKnowledgeUploadState()
    return
  }
  // 先拿修订稿：右栏详情卡与修订面板都要按 feedbackId 对上修订。
  await refreshKnowledgeRevisions()
  await refreshKnowledgeUploads()
  await refreshFeedbackQueue()
}

async function refreshFeedbackQueue() {
  feedbackError.value = ''
  if (!session.value || !hasCapability(session.value.capabilities, 'knowledge')) {
    feedback.value = []
    reviewedFeedback.value = []
    reviewedTotal.value = 0
    feedbackLoading.value = false
    return
  }
  feedbackLoading.value = true
  const [pending, reviewed] = await Promise.all([
    feedbackReviewQueue(session.value),
    feedbackReviewQueue(session.value, 'REVIEWED'),
  ])
  feedbackLoading.value = false
  if (pending.status !== 200 || !Array.isArray(pending.body)) {
    feedbackError.value = describeKnowledge(pending, '')
    feedback.value = []
    return
  }
  feedback.value = pending.body
  if (reviewed.status === 200 && Array.isArray(reviewed.body)) {
    // 五步条读的是「复核过多少条」，不是「还剩多少条可附稿」。
    reviewedTotal.value = reviewed.body.length
    // 已复核的全部保留在列表里：右栏详情卡要靠它持续显示附稿、依据条款与发布/退回入口，
    // 不能因为已经附过稿就把这条反馈从页面上抹掉（发布/退回仍走修订卡与确认框）。
    reviewedFeedback.value = reviewed.body
  }
  // REVIEWED 读失败时保留会话内已有的副本：刷新的主职责（待复核队列）已经成功，
  // 不该因为第二个读口不可用就把可附稿列表清空。
}

async function refreshKnowledgeRevisions() {
  revisionsError.value = ''
  if (!session.value || !hasCapability(session.value.capabilities, 'knowledge')) {
    revisions.value = []
    revisionsLoading.value = false
    return
  }
  revisionsLoading.value = true
  const result = await listKnowledgeRevisions(session.value)
  revisionsLoading.value = false
  if (result.status !== 200 || !Array.isArray(result.body)) {
    revisionsError.value = describeKnowledge(result, '')
    revisions.value = []
    return
  }
  revisions.value = result.body
}

const UPLOAD_ERROR_TEXT: Record<string, string> = {
  'kb.upload.empty': '文件为空，或没有可导入的 FAQ 内容',
  'kb.upload.format': '只支持 .md / .markdown / .csv',
  'kb.upload.encoding': '文件不是合法 UTF-8 编码',
  'kb.upload.csv_header': 'CSV 表头必须严格为 title,body,intent,domain',
  'kb.upload.csv_quote': 'CSV 引号格式不合法（未闭合或闭合后有多余字符）',
  'kb.upload.csv_row': 'CSV 数据行必须恰好 4 列且不能为空行',
  'kb.upload.entry_invalid': 'FAQ 标题/正文为空或超长，或 intent/domain 不合法',
  'kb.upload.scope_forbidden': '批量 FAQ 只能导入本店范围（scope=SHOP）',
  'kb.upload.too_large': '超过单文件上限：1 MiB / 200 条 / 500 个切块',
  'kb.upload.trace_not_found': '当前生效知识库中没有这条引用',
  'upload.not_found': '上传批次不存在或不属于本店',
  'upload.publish.in_progress': '该批次正在发布，请刷新后查看状态',
  'upload.effective': '该批次已经生效',
  'upload.rolled_back': '该批次已经回滚',
  'upload.not_effective': '只有已生效的上传批次可以回滚',
  downstream_unreachable: '发布/回滚编排失败；批次已按状态机保留，请刷新后重试',
}

function describeKnowledgeUpload(result: ApiResult<unknown>, done: string): string {
  if (result.status === 0) return messageOf(result.body) ?? '网关不可达'
  if (result.status === 401) return '登录已失效，请重新登录'
  const body = (result.body ?? {}) as { code?: unknown; error?: unknown; message?: unknown }
  const code = typeof body.code === 'string' ? body.code
    : typeof body.error === 'string' ? body.error : ''
  if (code && UPLOAD_ERROR_TEXT[code]) return UPLOAD_ERROR_TEXT[code]
  if (result.status >= 200 && result.status < 300) return done
  if (typeof body.message === 'string' && body.message) return body.message
  if (result.status === 403) return '这个账号没有访问知识上传的权限'
  return code || `动作失败（HTTP ${result.status}）`
}

async function refreshKnowledgeUploads() {
  if (!session.value || !hasCapability(session.value.capabilities, 'knowledge')) {
    clearKnowledgeUploadState()
    return
  }
  knowledgeUploadLoading.value = true
  const result = await listKnowledgeUploads(session.value)
  knowledgeUploadLoading.value = false
  if (result.status !== 200 || !Array.isArray(result.body)) {
    knowledgeUploads.value = []
    kbError.value = describeKnowledgeUpload(result, '')
    return
  }
  knowledgeUploads.value = result.body
  if (selectedKnowledgeUploadId.value
      && !result.body.some((batch) => batch.batchId === selectedKnowledgeUploadId.value)) {
    selectedKnowledgeUploadId.value = ''
    knowledgeUploadDetail.value = null
    knowledgeUploadTrace.value = null
  }
}

async function loadKnowledgeUploadDetail(batchId: string, announce: boolean): Promise<boolean> {
  if (!session.value) return false
  knowledgeUploadDetailLoading.value = true
  const result = await getKnowledgeUpload(batchId, session.value)
  knowledgeUploadDetailLoading.value = false
  if (result.status !== 200 || !result.body) {
    kbError.value = describeKnowledgeUpload(result, '')
    return false
  }
  const batch = result.body as KnowledgeUploadBatch
  selectedKnowledgeUploadId.value = batchId
  knowledgeUploadDetail.value = batch
  knowledgeUploadTrace.value = null
  if (announce) {
    kbNote.value = `预览已按发布口径重新计算：${batch.entryCount} 条 FAQ，${batch.chunkCount} 个切块。`
  }
  return true
}

async function previewKnowledgeUpload(batchId: string) {
  if (!session.value || inFlight.value) return
  inFlight.value = `kb:upload-preview:${batchId}`
  kbNote.value = ''
  kbError.value = ''
  const ok = await loadKnowledgeUploadDetail(batchId, true)
  inFlight.value = ''
  if (!ok && !kbError.value) kbError.value = '读取批次预览失败'
}

async function uploadKnowledge(request: KnowledgeUploadRequest) {
  if (!session.value || inFlight.value) return
  inFlight.value = 'kb:upload'
  kbNote.value = ''
  kbError.value = ''
  const result = await uploadKnowledgeFile(
    request.file,
    { title: request.title, intent: request.intent, domain: request.domain },
    session.value,
  )
  inFlight.value = ''
  if (result.status === 200 && result.body && !Array.isArray(result.body)) {
    const batch = result.body as KnowledgeUploadBatch
    selectedKnowledgeUploadId.value = batch.batchId
    knowledgeUploadDetail.value = batch
    knowledgeUploadTrace.value = null
    await refreshKnowledgeUploads()
    kbNote.value = `已校验并生成预览：${batch.entryCount} 条 FAQ，${batch.chunkCount} 个切块；尚未发布。`
    return
  }
  kbError.value = describeKnowledgeUpload(result, '上传失败')
}

async function publishKnowledgeUploadBatch(batchId: string) {
  if (!session.value || inFlight.value) return
  inFlight.value = `kb:upload-publish:${batchId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await publishKnowledgeUpload(batchId, session.value)
  inFlight.value = ''
  if (result.status === 200 && result.body && !Array.isArray(result.body)) {
    const outcome = result.body as KnowledgeUploadOutcome
    await refreshKnowledgeUploads()
    if (selectedKnowledgeUploadId.value === batchId) await loadKnowledgeUploadDetail(batchId, false)
    kbNote.value = `发布成功：批次已生效，新纪元 ${outcome.kbEpoch}（target=${outcome.targetEpoch}）。`
    return
  }
  await refreshKnowledgeUploads()
  if (selectedKnowledgeUploadId.value === batchId) await loadKnowledgeUploadDetail(batchId, false)
  kbError.value = describeKnowledgeUpload(result, '发布失败')
}

async function rollbackKnowledgeUploadBatch(batchId: string) {
  if (!session.value || inFlight.value) return
  inFlight.value = `kb:upload-rollback:${batchId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await rollbackKnowledgeUpload(batchId, session.value)
  inFlight.value = ''
  if (result.status === 200 && result.body && !Array.isArray(result.body)) {
    const outcome = result.body as KnowledgeUploadOutcome
    await refreshKnowledgeUploads()
    if (selectedKnowledgeUploadId.value === batchId) await loadKnowledgeUploadDetail(batchId, false)
    if (knowledgeUploadTrace.value?.batchId === batchId) knowledgeUploadTrace.value = null
    kbNote.value = `回滚成功：已推进到新纪元 ${outcome.kbEpoch}，该批次旧内容不再命中。`
    return
  }
  await refreshKnowledgeUploads()
  if (selectedKnowledgeUploadId.value === batchId) await loadKnowledgeUploadDetail(batchId, false)
  kbError.value = describeKnowledgeUpload(result, '回滚失败')
}

async function traceKnowledgeUploadRule(ruleId: string) {
  if (!session.value || inFlight.value) return
  inFlight.value = `kb:upload-trace:${ruleId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await traceKnowledgeUpload(ruleId, session.value)
  inFlight.value = ''
  if (result.status === 200 && result.body && !Array.isArray(result.body)) {
    const trace = result.body as KnowledgeUploadTrace
    knowledgeUploadTrace.value = trace
    kbNote.value = `引用已回溯到批次 ${trace.batchId} / 条目 ${trace.entryId}。`
    return
  }
  knowledgeUploadTrace.value = null
  kbError.value = describeKnowledgeUpload(result, '引用回溯失败')
}

/**
 * 复核一条反馈：PENDING → REVIEWED。
 *
 * <p>成功后立刻把表单展开到这条反馈上——复核的下一步就是附稿，不让人再到列表里找一遍。
 * 服务端队列里这一行随即消失，所以副本另存 `reviewedFeedback`。
 */
async function reviewFeedbackItem(feedbackId: string) {
  if (!session.value || inFlight.value) return
  inFlight.value = `kb:review:${feedbackId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await reviewFeedback(feedbackId, session.value)
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    const reviewed = (result.body as FeedbackItem | undefined)
    if (reviewed?.id && !reviewedFeedback.value.some((item) => item.id === reviewed.id)) {
      reviewedFeedback.value = [reviewed, ...reviewedFeedback.value]
    }
    kbNote.value = `已复核 ${feedbackId}。下一步：给它附一版修订稿（正文由你写）。`
    draftFeedbackId.value = feedbackId
    draft.value = emptyDraft()
    await refreshFeedbackQueue()
    return
  }
  kbError.value = describeKnowledge(result, '')
}

function pickFeedbackToDraft(feedbackId: string) {
  draftFeedbackId.value = feedbackId
  draft.value = emptyDraft()
  kbError.value = ''
  kbNote.value = ''
}

function cancelDraft() {
  if (inFlight.value) return
  draftFeedbackId.value = ''
  draft.value = emptyDraft()
}

async function submitDraft() {
  const feedbackId = draftFeedbackId.value
  if (!session.value || !feedbackId || inFlight.value) return
  inFlight.value = 'kb:file'
  kbNote.value = ''
  kbError.value = ''
  const result = await fileRevision(
    feedbackId,
    {
      title: draft.value.title.trim(),
      body: draft.value.body.trim(),
      intent: draft.value.intent,
      domain: draft.value.domain,
      scope: draft.value.scope,
    },
    session.value,
  )
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    kbNote.value = '已附稿。它是草稿：发布前不进语料；发布后网关会持锁双写并推进纪元，即时生效。'
    draftFeedbackId.value = ''
    draft.value = emptyDraft()
    await refreshKnowledgeRevisions()
    await refreshFeedbackQueue()
    return
  }
  kbError.value = describeKnowledge(result, '')
}

async function publishKnowledgeRevision(revisionId: string): Promise<boolean> {
  if (!session.value || inFlight.value) return false
  inFlight.value = `kb:publish:${revisionId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await publishRevision(revisionId, session.value)
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    // 只记本会话本人发布的这一条；随后重拉列表不会冲掉它（B7-A）。
    if (!publishedIds.value.includes(revisionId)) publishedIds.value = [...publishedIds.value, revisionId]
    const epoch = (result.body as { kbEpoch?: number } | null)?.kbEpoch
    kbNote.value = epoch
      ? `已生效（纪元 ${epoch}）：新条款已写入检索索引，买家下一次提问即可引用。`
      : '已生效：新条款已写入检索索引，买家下一次提问即可引用。'
    await refreshKnowledgeRevisions()
    return true
  }
  kbError.value = describeKnowledge(result, '')
  // 编排失败时行已落 FAILED：重拉列表，让卡片显示「失败，可重试」。
  await refreshKnowledgeRevisions()
  return false
}

/** B14-SP：FAILED 修订原 id 重试；不弹二次确认——它不是终态动作，失败还能再来。 */
async function retryKnowledgeRevision(revisionId: string): Promise<boolean> {
  if (!session.value || inFlight.value) return false
  inFlight.value = `kb:retry:${revisionId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await retryRevision(revisionId, session.value)
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    if (!publishedIds.value.includes(revisionId)) publishedIds.value = [...publishedIds.value, revisionId]
    const epoch = (result.body as { kbEpoch?: number } | null)?.kbEpoch
    kbNote.value = epoch
      ? `重试成功，已生效（纪元 ${epoch}）。`
      : '重试成功，已生效：新条款已写入检索索引。'
    await refreshKnowledgeRevisions()
    return true
  }
  kbError.value = describeKnowledge(result, '')
  await refreshKnowledgeRevisions()
  return false
}

async function rejectKnowledgeRevision(revisionId: string): Promise<boolean> {
  if (!session.value || inFlight.value) return false
  inFlight.value = `kb:reject:${revisionId}`
  kbNote.value = ''
  kbError.value = ''
  const result = await rejectRevision(revisionId, session.value)
  inFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    kbNote.value = '已驳回。这一版不会进语料；反馈仍然停在「已复核」。'
    await refreshKnowledgeRevisions()
    return true
  }
  kbError.value = describeKnowledge(result, '')
  return false
}

/**
 * 发布/驳回是单向终态（B13）：点按钮只开确认框，API 要等框里再次确认。
 *
 * <p>`inFlight` 只认当前动作，框开着但还没提交时不算在途。
 */
const revisionActionInFlight = computed(
  () => !!revisionAction.value
    && inFlight.value === `kb:${revisionAction.value.kind}:${revisionAction.value.revisionId}`,
)

function requestRevisionAction(kind: 'publish' | 'reject', revisionId: string) {
  if (!session.value || inFlight.value) return
  revisionAction.value = { kind, revisionId }
  revisionActionError.value = ''
}

function closeRevisionAction() {
  if (inFlight.value) return
  revisionAction.value = null
  revisionActionError.value = ''
}

async function confirmRevisionAction() {
  const action = revisionAction.value
  if (!action || !session.value || inFlight.value) return
  revisionActionError.value = ''
  const ok = action.kind === 'publish'
    ? await publishKnowledgeRevision(action.revisionId)
    : await rejectKnowledgeRevision(action.revisionId)
  if (ok) {
    revisionAction.value = null
    revisionActionError.value = ''
    return
  }
  // 失败留在框内：发布/驳回的 400/409 要贴着这次动作显示，而不是关掉框只留全局提示。
  revisionActionError.value = kbError.value || `${action.kind === 'publish' ? '发布' : '驳回'}失败`
}

/**
 * 从工单队列跳到知识视图去复核某条反馈（round46 票 194）。
 *
 * <p>只切视图 + 留一句指路，不预设「正在复核」：复核仍是知识视图里的显式动作，
 * 工单详情只是把入口从「翻队列找反馈号」变成一次点击。
 */
function openFeedbackReview(feedbackId: string) {
  kbError.value = ''
  kbNote.value = `来自工单队列：在待复核列表里找到反馈 ${feedbackId}，复核后再附稿。`
  locateFeedbackId.value = feedbackId
  locateSeq.value += 1
  selectView('knowledge')
}

async function refreshStaff() {
  if (!session.value) return
  staffLoading.value = true; staffError.value = ''
  const res = await listStaff(session.value)
  staffLoading.value = false
  if (res.status === 200 && Array.isArray(res.body)) staff.value = res.body as StaffAccount[]
  else staffError.value = messageOf(res.body) ?? `员工列表读取失败（HTTP ${res.status}）`
}

function selectView(next: WorkspaceView) {
  view.value = next
  if (!session.value || !canView(session.value.capabilities, next)) {
    // 不清空当前数据：用户可能只是误点。主区会显示 403 状态与返回入口。
    return
  }
  if (next === 'refunds') void refreshRefunds()
  if (next === 'quality' && (!quality.value || qualityError.value)) void refreshQuality()
  if (next === 'operations' && (!operations.value || operationsError.value)) void refreshOperations()
  if (next === 'channels') void refreshChannels()
  if (next === 'conversations') void refreshConversations()
  if (next === 'knowledge') void refreshKnowledge()
  if (next === 'staff') void refreshStaff()
}

async function refreshConversations() {
  conversationError.value = ''
  if (!session.value || !hasCapability(session.value.capabilities, 'conversations')) {
    conversations.value = []
    conversationLoading.value = false
    resetConversationMemory()
    return
  }
  conversationLoading.value = true
  const result = await listChannelConversations(session.value)
  conversationLoading.value = false
  if (result.status !== 200) {
    conversationError.value = describe(result, '')
    conversations.value = []
    resetConversationMemory()
    return
  }
  const list = (result.body as { conversations?: ChannelConversation[] }).conversations ?? []
  conversations.value = list
  const pendingMatches = pendingConversation && list.some((c) => c.conversationId === pendingConversation)
  if (pendingMatches) {
    selectedConversationId.value = pendingConversation
    pendingConversation = ''
    conversationReply.value = ''
  } else if (!list.some((c) => c.conversationId === selectedConversationId.value)) {
    selectedConversationId.value = list[0]?.conversationId ?? ''
    conversationReply.value = ''
  }
  const chosen = list.find((c) => c.conversationId === selectedConversationId.value)
  void refreshConversationMemory()
  if (chosen?.unread) void readConversation(chosen.conversationId)
}

function resetConversationMemory() {
  conversationMemoryRequest += 1
  conversationMemory.value = null
  conversationMemoryLoading.value = false
  conversationMemoryError.value = ''
  conversationMemoryNote.value = ''
  conversationMemoryDeleting.value = false
  conversationCopilot.value = null
  conversationCopilotNote.value = ''
}

async function refreshConversationMemory() {
  const conversation = selectedConversation.value
  const request = ++conversationMemoryRequest
  conversationMemoryError.value = ''
  conversationMemoryNote.value = ''
  if (!session.value || !conversation || !hasCapability(session.value.capabilities, 'conversations')) {
    conversationMemory.value = null
    conversationMemoryLoading.value = false
    return
  }
  if (conversationMemory.value?.conversationId !== conversation.conversationId) {
    conversationMemory.value = null
  }
  conversationMemoryLoading.value = true
  const result = await getConversationMemory(
    session.value,
    conversation.conversationId,
    conversation.customerId,
  )
  if (request !== conversationMemoryRequest
      || selectedConversation.value?.conversationId !== conversation.conversationId) return
  conversationMemoryLoading.value = false
  if (result.status === 200) {
    conversationMemory.value = result.body as ConversationMemory
    return
  }
  conversationMemory.value = null
  conversationMemoryError.value = describe(result, '')
}

async function deleteSelectedConversationMemory() {
  const conversation = selectedConversation.value
  if (!session.value || !conversation || conversationMemoryDeleting.value) return
  conversationMemoryDeleting.value = true
  conversationMemoryError.value = ''
  conversationMemoryNote.value = ''
  const result = await deleteConversationMemory(
    session.value,
    conversation.conversationId,
    conversation.customerId,
  )
  conversationMemoryDeleting.value = false
  if (selectedConversationId.value !== conversation.conversationId) return
  if (result.status >= 200 && result.status < 300) {
    conversationMemory.value = result.body as ConversationMemory
    conversationMemoryNote.value = '摘要与槽位已删除，审计已记录；会话可继续。'
    return
  }
  conversationMemoryError.value = describe(result, '')
}

function selectConversation(id: string) {
  resetConversationMemory()
  selectedConversationId.value = id
  conversationReply.value = ''
  conversationError.value = ''
  conversationNote.value = ''
  void refreshConversationMemory()
  void readConversation(id)
}

function base64UrlToArrayBuffer(value: string): ArrayBuffer {
  const padding = '='.repeat((4 - (value.length % 4)) % 4)
  const base64 = (value + padding).replace(/-/g, '+').replace(/_/g, '/')
  const raw = window.atob(base64)
  return Uint8Array.from([...raw].map((c) => c.charCodeAt(0))).buffer as ArrayBuffer
}

async function registerServiceWorker(): Promise<ServiceWorkerRegistration | null> {
  if (!('serviceWorker' in navigator)) return null
  if (serviceWorkerRegistration) return serviceWorkerRegistration
  try {
    serviceWorkerRegistration = await navigator.serviceWorker.register('/workspace/sw.js')
    await navigator.serviceWorker.ready
    return serviceWorkerRegistration
  } catch {
    return null
  }
}

async function enablePush(): Promise<boolean> {
  if (!session.value
      || !hasCapability(session.value.capabilities, 'conversations')
      || !('PushManager' in window)) return false
  const registration = await registerServiceWorker()
  if (!registration) return false
  try {
    let subscription = await registration.pushManager.getSubscription()
    if (!subscription) {
      const key = await channelPushPublicKey(session.value)
      const publicKey = key.status === 200 ? (key.body as { publicKey?: string }).publicKey : undefined
      if (!publicKey) return false
      subscription = await registration.pushManager.subscribe({
        userVisibleOnly: true,
        applicationServerKey: base64UrlToArrayBuffer(publicKey),
      })
    }
    const json = subscription.toJSON()
    const p256dh = json.keys?.p256dh
    const auth = json.keys?.auth
    if (!p256dh || !auth) return false
    const result = await subscribeChannelPush(session.value, {
      endpoint: subscription.endpoint,
      p256dh,
      auth,
    })
    if (result.status < 200 || result.status >= 300) return false
    pushSubscribed.value = true
    return true
  } catch {
    return false
  }
}

async function restorePush() {
  if (!notificationsEnabled.value
      || !session.value
      || !hasCapability(session.value.capabilities, 'conversations')) return
  const registration = await registerServiceWorker()
  if (!registration) return
  const existing = await registration.pushManager.getSubscription()
  if (existing) await enablePush()
}

function handleServiceWorkerMessage(event: MessageEvent) {
  const data = event.data as { type?: string; conversationId?: string } | null
  if (data?.type !== 'channel-notification-click' || !data.conversationId) return
  if (!session.value || !hasCapability(session.value.capabilities, 'conversations')) return
  view.value = 'conversations'
  selectedConversationId.value = data.conversationId
  void refreshConversations()
}

async function toggleNotifications() {
  if (notificationsEnabled.value) {
    notificationsEnabled.value = false
    pushSubscribed.value = false
    localStorage.removeItem(NOTIFY_KEY)
    const registration = await registerServiceWorker()
    const subscription = await registration?.pushManager.getSubscription()
    if (subscription) {
      if (session.value) await unsubscribeChannelPush(session.value, subscription.endpoint)
      await subscription.unsubscribe()
    }
    return
  }
  await enableNotifications()
}

async function enableNotifications() {
  notificationError.value = ''
  if (typeof window === 'undefined' || !('Notification' in window)) {
    notificationError.value = '当前浏览器不支持桌面通知'
    return
  }
  if (Notification.permission === 'denied') {
    notificationError.value = '浏览器已拒绝通知，请在站点权限里改为允许'
    return
  }
  const permission = await Notification.requestPermission()
  if (permission === 'granted') {
    notificationsEnabled.value = true
    localStorage.setItem(NOTIFY_KEY, '1')
    await enablePush()
    return
  }
  notificationsEnabled.value = false
  localStorage.removeItem(NOTIFY_KEY)
  notificationError.value = '未获得通知权限'
}

async function toggleSound() {
  notificationError.value = ''
  if (soundEnabled.value) {
    soundEnabled.value = false
    localStorage.removeItem(SOUND_KEY)
    return
  }
  try {
    audioContext ??= new AudioContext()
    await audioContext.resume()
    soundEnabled.value = true
    localStorage.setItem(SOUND_KEY, '1')
  } catch {
    notificationError.value = '浏览器未能启用音频，请检查站点声音权限'
  }
}

function playChime() {
  if (!soundEnabled.value || !audioContext) return
  const oscillator = audioContext.createOscillator()
  const gain = audioContext.createGain()
  oscillator.type = 'sine'
  oscillator.frequency.value = 880
  gain.gain.setValueAtTime(0.08, audioContext.currentTime)
  gain.gain.exponentialRampToValueAtTime(0.001, audioContext.currentTime + 0.25)
  oscillator.connect(gain)
  gain.connect(audioContext.destination)
  oscillator.start()
  oscillator.stop(audioContext.currentTime + 0.26)
}

function notifyConversation(conversation: ChannelConversation) {
  if (!conversation || (conversation.unread ?? 0) <= 0) return
  const last = conversation.messages[conversation.messages.length - 1]
  if (!last || last.role !== 'user') return
  if (conversation.conversationId === selectedConversationId.value && document.visibilityState === 'visible') {
    return
  }
  playChime()
  if (pushSubscribed.value || !notificationsEnabled.value) return
  const notification = new Notification(`新的渠道消息 · ${conversation.channel}`, {
    body: conversation.lastMessage || '买家发来一条新消息',
    tag: conversation.conversationId,
  })
  notification.onclick = () => {
    window.focus()
    if (!session.value || !hasCapability(session.value.capabilities, 'conversations')) return
    view.value = 'conversations'
    resetConversationMemory()
    selectedConversationId.value = conversation.conversationId
    void refreshConversationMemory()
    void readConversation(conversation.conversationId)
    notification.close()
  }
}

function applyConversationStream(updated: ChannelConversation) {
  notifyConversation(updated)
  replaceConversation(updated)
  if (updated.conversationId === selectedConversationId.value && (updated.unread ?? 0) > 0) {
    void readConversation(updated.conversationId)
  }
}

async function readConversation(id: string) {
  if (!session.value) return
  const current = conversations.value.find((c) => c.conversationId === id)
  if (!current || !current.unread) return
  const result = await markConversationRead(session.value, id)
  if (result.status >= 200 && result.status < 300) {
    const body = result.body as { conversation?: ChannelConversation }
    if (body.conversation) replaceConversation(body.conversation)
  }
}

function startConversationStream() {
  if (!session.value
      || !hasCapability(session.value.capabilities, 'conversations')
      || conversationStreamAbort) return
  const controller = new AbortController()
  conversationStreamAbort = controller
  void streamChannelConversations(session.value, applyConversationStream, controller.signal)
    .catch(() => {
      // 断开后由 finally 统一重连
    })
    .finally(() => {
      if (controller.signal.aborted) return
      conversationStreamAbort = null
      // 断线期间到达的会话/未读不会经过 SSE，重连前先补拉一次列表（B13）。
      void refreshConversations()
      window.clearTimeout(conversationRetry)
      conversationRetry = window.setTimeout(startConversationStream, 5_000)
    })
}

function stopConversationStream() {
  window.clearTimeout(conversationRetry)
  conversationStreamAbort?.abort()
  conversationStreamAbort = null
}

function replaceConversation(updated: ChannelConversation) {
  const index = conversations.value.findIndex((c) => c.conversationId === updated.conversationId)
  if (index >= 0) {
    conversations.value[index] = updated
  } else {
    conversations.value = [updated, ...conversations.value]
  }
}

async function runConversation(action: 'takeover' | 'release') {
  if (!session.value || !selectedConversation.value || conversationInFlight.value) return
  const id = selectedConversation.value.conversationId
  conversationInFlight.value = `${id}:${action}`
  conversationError.value = ''
  conversationNote.value = ''
  const result =
    action === 'takeover'
      ? await takeoverConversation(session.value, id)
      : await releaseConversation(session.value, id)
  conversationInFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    const body = result.body as {
      conversation?: ChannelConversation
      noticeSent?: boolean
      copilot?: CopilotSuggestion
    }
    if (body.conversation) replaceConversation(body.conversation)
    conversationCopilot.value = action === 'takeover' ? (body.copilot ?? null) : null
    conversationCopilotNote.value = ''
    if (action === 'takeover' && body.copilot?.draft) {
      conversationReply.value = body.copilot.draft
    } else if (action === 'takeover') {
      conversationReply.value = ''
    }
    // B10-A：只有后端明确告知通知未送达时才改口径；缺字段按旧文案（向后兼容）。
    conversationNote.value = handoffNote(
      body.conversation?.channel ?? selectedConversation.value?.channel ?? '',
      action,
      body.noticeSent,
    )
    return
  }
  conversationError.value = describe(result, '')
}

async function rejectSelectedCopilotDraft() {
  const conversation = selectedConversation.value
  const copilot = conversationCopilot.value
  if (!session.value || !conversation || !copilot || conversationInFlight.value) return
  conversationInFlight.value = `${conversation.conversationId}:reject-draft`
  conversationError.value = ''
  conversationCopilotNote.value = ''
  const result = await rejectCopilotDraft(
    session.value,
    conversation.conversationId,
    copilot.draftId,
    copilot.citations.length,
  )
  conversationInFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    conversationReply.value = ''
    conversationCopilotNote.value = '已记录「不采用」审计，可人工撰写回复。'
    return
  }
  conversationError.value = describe(result, '')
}

async function sendConversationReply() {
  const conversation = selectedConversation.value
  const text = conversationReply.value.trim()
  if (!session.value || !conversation || conversationInFlight.value) return
  if (!text) {
    conversationError.value = '回复内容不能为空'
    return
  }
  conversationInFlight.value = `${conversation.conversationId}:reply`
  conversationError.value = ''
  conversationNote.value = ''
  const copilot = conversationCopilot.value
  // 采纳（未改直接发送）/ 修改（编辑后发送）由后端按 draftText 与发送文本判等并写审计。
  const draft = copilot && copilot.draftId
    ? { draftId: copilot.draftId, draftText: copilot.draft, citationCount: copilot.citations.length }
    : undefined
  const result = await replyConversation(session.value, conversation.conversationId, text, draft)
  conversationInFlight.value = ''
  if (result.status >= 200 && result.status < 300) {
    const body = result.body as { conversation?: ChannelConversation }
    if (body.conversation) replaceConversation(body.conversation)
    conversationCopilot.value = null
    conversationCopilotNote.value = ''
    conversationReply.value = ''
    // 回执按渠道（B9-A）：只有飞书能说「已发送到飞书」；网页会话只记入会话。
    conversationNote.value = replyNote(conversation.channel)
    void refreshConversationMemory()
    return
  }
  conversationError.value = describe(result, '')
}

async function refreshChannels() {
  channelError.value = ''
  channelProbe.value = null
  if (!session.value || !hasCapability(session.value.capabilities, 'channels')) {
    channel.value = null
    channelLoading.value = false
    return
  }
  channelLoading.value = true
  const result = await listChannels(session.value)
  channelLoading.value = false
  if (result.status !== 200) {
    channelError.value = describe(result, '')
    channel.value = null
    return
  }
  const list = (result.body as { channels?: ChannelConnection[] }).channels ?? []
  channel.value = list[0] ?? null
  if (channel.value) {
    channelForm.value = {
      enabled: channel.value.enabled,
      appId: '',
      appSecret: '',
      tenant: channel.value.tenant,
      customer: channel.value.customer,
      identityFile: '',
    }
  }
}

async function testChannel() {
  if (!session.value || channelTesting.value) return
  channelTesting.value = true
  channelProbe.value = null
  channelError.value = ''
  const result = await testFeishu(
    session.value,
    channelForm.value.appId.trim(),
    channelForm.value.appSecret.trim(),
  )
  channelTesting.value = false
  if (result.status !== 200) {
    channelError.value = describe(result, '')
    return
  }
  channelProbe.value = result.body as ChannelProbe
}

async function testWebhookUrl(url: string) {
  if (!session.value || webhookTesting.value) return
  webhookTesting.value = true
  webhookProbe.value = null
  const result = await testWebhook(session.value, url.trim())
  webhookTesting.value = false
  webhookProbe.value = result.status >= 200 && result.status < 300
    ? (result.body as WebhookProbeResult)
    : { ok: false, message: describe(result, '目标地址不允许') }
}

async function saveChannel() {
  if (!session.value || channelSaving.value) return
  channelSaving.value = true
  channelNote.value = ''
  channelError.value = ''
  const result = await saveFeishu(session.value, {
    enabled: channelForm.value.enabled,
    appId: channelForm.value.appId.trim(),
    appSecret: channelForm.value.appSecret.trim(),
    tenant: channelForm.value.tenant.trim(),
    customer: channelForm.value.customer.trim(),
    identityFile: channelForm.value.identityFile.trim(),
  })
  channelSaving.value = false
  if (result.status >= 200 && result.status < 300) {
    const saved = result.body as ChannelSaveResult
    channelForm.value.appSecret = ''
    channelForm.value.appId = ''
    channelNote.value = saved.message || (saved.applied ? '配置已生效。' : '配置已保存。')
    await refreshChannels()
    return
  }
  const failed = result.body as Partial<ChannelSaveResult>
  channelError.value = failed.message || describe(result, '')
}

async function refreshRefunds() {
  refundError.value = ''
  if (!session.value) {
    refunds.value = []
    return
  }
  if (!hasCapability(session.value.capabilities, 'refunds')) {
    refunds.value = []
    return
  }
  const result = await listPendingRefunds(session.value)
  if (result.status === 0) {
    refundError.value = messageOf(result.body) ?? '网关不可达'
    refunds.value = []
    return
  }
  if (result.status === 401 || result.status === 403) {
    refundError.value = describe(result, '')
    refunds.value = []
    return
  }
  if (!Array.isArray(result.body)) {
    refundError.value = messageOf(result.body) ?? `退款队列读取失败（HTTP ${result.status}）`
    refunds.value = []
    return
  }
  refunds.value = result.body
}

/** 资金动作的确认框：把金额、订单、责任人摆出来，不用浏览器原生 confirm。 */
function openRefund(refund: RefundItem, decision: 'APPROVE' | 'REJECT', note = '') {
  if (!session.value || refundInFlight.value) return
  refundTarget.value = refund
  refundDecision.value = decision
  refundDialogNote.value = note
  refundDialogError.value = ''
}

function closeRefund() {
  if (refundInFlight.value) return
  refundTarget.value = null
  refundDialogNote.value = ''
  refundDialogError.value = ''
}

async function confirmRefund() {
  const refund = refundTarget.value
  if (!refund || !session.value || refundInFlight.value) return
  const decision = refundDecision.value
  const note = refundDialogNote.value.trim()
  refundInFlight.value = refund.refundId
  refundNote.value = ''
  refundDialogError.value = ''
  const result = await reviewRefund(refund.refundId, decision, note, session.value)
  refundInFlight.value = 0
  if (result.status >= 200 && result.status < 300) {
    lastRefundReceipt.value = {
      refundId: refund.refundId,
      orderNo: refund.orderNo,
      amountFen: refund.amountFen,
      decision,
      note,
    }
    refundTarget.value = null
    refundDialogNote.value = ''
    refundNote.value = describe(result, decision === 'APPROVE' ? '已放行' : '已驳回')
    await refreshRefunds()
    return
  }
  refundDialogError.value = describe(result, '')
}

function openTicketFromRefund(ticketId: string) {
  selectView('queue')
  selectTicket(ticketId)
}

async function openTicketFromConversation(ticketId = '') {
  if (ticketId && !tickets.value.some((ticket) => ticket.id === ticketId)) {
    if (queue.value !== 'ALL') {
      queue.value = 'ALL'
      await refresh()
    }
    statusFilter.value = 'ALL'
  }
  selectView('queue')
  if (ticketId) selectTicket(ticketId)
}

/**
 * 状态板右半的真实 403：用演示坐席登录拿到真实令牌，再请求运营摘要。
 * 不写 sessionStorage，不改变当前坐席会话；结果原样呈现 HTTP 状态与错误码。
 */
async function verifyBoardDenial() {
  boardChecking.value = true
  const loginResult = await demoLogin('T001', 'agent')
  if (loginResult.status !== 200) {
    boardChecking.value = false
    boardDenial.value = { status: loginResult.status, code: '', message: describe(loginResult, '') }
    return
  }
  const logged = loginResult.body as Session
  boardDenial.value = await probeOperationsBoundary(logged.token)
  boardChecking.value = false
}

onMounted(() => {
  if (stateBoardMode) {
    void verifyBoardDenial()
    return
  }
  setUnauthorizedHandler(onUnauthorized)
  setRefreshHandler(renewSession)
  void registerServiceWorker().then(() => {
    if (notificationsEnabled.value) void restorePush()
  })
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.addEventListener('message', handleServiceWorkerMessage)
  }
  if (session.value) {
    if (!canView(session.value.capabilities, view.value) && !requestedView) {
      view.value = firstVisibleView(session.value.capabilities) ?? 'queue'
    }
    if (hasCapability(session.value.capabilities, 'tickets')) void refresh()
    if (hasCapability(session.value.capabilities, 'refunds')) void refreshRefunds()
    if (hasCapability(session.value.capabilities, 'conversations')) {
      void refreshConversations()
      startConversationStream()
    }
    if (hasCapability(session.value.capabilities, 'knowledge')) void refreshKnowledge()
  }
  if (canPollQueue()) startQueuePolling()
  else stopQueuePolling()
  timer = window.setInterval(() => {
    now.value = Date.now()
  }, 10_000)
})

onUnmounted(() => {
  setUnauthorizedHandler(null)
  setRefreshHandler(null)
  window.clearInterval(timer)
  stopQueuePolling()
  if (queuePollingBound) {
    document.removeEventListener('visibilitychange', onVisibilityChange)
    queuePollingBound = false
  }
  stopConversationStream()
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.removeEventListener('message', handleServiceWorkerMessage)
  }
})

function readStoredSession(): Session | null {
  const raw = sessionStorage.getItem(STORAGE_KEY)
  if (!raw) return null
  try {
    const stored = JSON.parse(raw) as Session
    return {
      ...stored,
      capabilities: normalizeCapabilities(stored.capabilities, stored.role),
    }
  } catch (unreadable) {
    sessionStorage.removeItem(STORAGE_KEY)
    return null
  }
}

function clearStoredSession() {
  sessionStorage.removeItem(STORAGE_KEY)
}
</script>

<template>
  <StateBoardView v-if="stateBoardMode" :denial="boardDenial" :checking="boardChecking" />
  <main v-else class="shell">
    <TopBar
      :who="who"
      :has-session="!!session"
      :role="session?.role ?? ''"
      :tenant-id="session?.tenantId ?? ''"
      @refresh="refresh"
      @open-password="showPassword = true"
      @sign-out="signOut"
    />

    <PasswordDialog
      v-if="showPassword && session?.accountId"
      :token="session.token"
      @close="showPassword = false"
      @changed="onPasswordChanged"
    />

    <LoginCard
      v-if="!session"
      v-model:tenant="tenant"
      v-model:username="username"
      v-model:password="password"
      v-model:show-login="showLogin"
      :demo-loading="demoLoading"
      :login-loading="loginLoading"
      :login-error="loginError"
      @demo-login="doDemoLogin"
      @submit="doLogin"
    />

    <template v-else>
      <div class="console">
        <SideNav
          :view="view"
          :ticket-count="tickets.length"
          :unread="conversationUnread"
          :refund-count="refunds.length"
          :knowledge-count="knowledgeTodo"
          :tenant-id="session.tenantId"
          :capabilities="session.capabilities"
          :role="session.role"
          :refresh-seconds="QUEUE_REFRESH_MS / 1000"
          @select="selectView"
        />

        <div class="work-area">
          <section v-if="!currentViewAllowed" class="access-denied" role="alert">
            <div class="denied-card">
              <span class="denied-mark" aria-hidden="true">!</span>
              <h2>这个账号不能访问「{{ VIEW_LABEL[view] }}」</h2>
              <p>{{ accessDeniedMessage }} 需要该视图权限时，请联系店铺管理员开通。</p>
              <div class="denied-actions">
                <button
                  v-if="session.capabilities.includes('tickets')"
                  class="primary"
                  type="button"
                  @click="selectView('queue')"
                >返回工单队列</button>
                <button class="ghost" type="button" @click="signOut">换账号</button>
              </div>
            </div>
            <p class="denied-note">买家的 403 与坐席的 403 不是同一句话。</p>
          </section>

          <QueueView
            v-else-if="view === 'queue'"
            :queue="queue"
            :status-filter="statusFilter"
            :selected-id="selectedId"
            :tickets="tickets"
            :filtered="filtered"
            :counts="counts"
            :selected="selected"
            :refund-count="refunds.length"
            :loading="loading"
            :load-error="loadError"
            :in-flight="inFlight"
            :now="now"
            @change-queue="changeQueue"
            @set-filter="setFilter"
            @select="selectTicket"
            @refresh="refresh"
            @claim="run($event, 'claim')"
            @release="run($event, 'release')"
            @resolve="openResolve"
            @open-refunds="selectView('refunds')"
            @review-feedback="openFeedbackReview"
          />

          <ConversationsView
            v-else-if="view === 'conversations'"
            v-model:reply="conversationReply"
            :conversations="conversations"
            :tickets="allTickets"
            :selected-conversation="selectedConversation"
            :selected-conversation-id="selectedConversationId"
            :conversation-loading="conversationLoading"
            :notifications-enabled="notificationsEnabled"
            :sound-enabled="soundEnabled"
            :conversation-in-flight="conversationInFlight"
            :memory="conversationMemory"
            :memory-loading="conversationMemoryLoading"
            :memory-error="conversationMemoryError"
            :memory-note="conversationMemoryNote"
            :memory-deleting="conversationMemoryDeleting"
            :copilot="conversationCopilot"
            :copilot-note="conversationCopilotNote"
            @refresh="refreshConversations"
            @toggle-notifications="toggleNotifications"
            @toggle-sound="toggleSound"
            @select="selectConversation"
            @takeover="runConversation('takeover')"
            @release="runConversation('release')"
            @reply="sendConversationReply"
            @reject-draft="rejectSelectedCopilotDraft"
            @refresh-memory="refreshConversationMemory"
            @delete-memory="deleteSelectedConversationMemory"
            @open-queue="openTicketFromConversation"
          />

          <RefundsView
            v-else-if="view === 'refunds'"
            :refunds="refunds"
            :refund-error="refundError"
            :refund-in-flight="refundInFlight"
            :refund-tickets="refundTickets"
            :receipt="lastRefundReceipt"
            @open="openRefund"
            @open-ticket="openTicketFromRefund"
          />

          <template v-else-if="view === 'knowledge'">
            <KnowledgeView
              v-model:draft="draft"
              :tenant-id="session.tenantId"
              :feedback="feedback"
              :feedback-loading="feedbackLoading"
              :feedback-error="feedbackError"
              :reviewed="reviewedFeedback"
              :reviewed-total="reviewedTotal"
              :draft-feedback-id="draftFeedbackId"
              :revisions="revisions"
              :revisions-loading="revisionsLoading"
              :revisions-error="revisionsError"
              :published-ids="publishedIds"
              :in-flight="inFlight"
              :locate-feedback-id="locateFeedbackId"
              :locate-seq="locateSeq"
              @refresh="refreshKnowledge"
              @review="reviewFeedbackItem"
              @pick-feedback="pickFeedbackToDraft"
              @cancel-draft="cancelDraft"
              @file="submitDraft"
              @publish="requestRevisionAction('publish', $event)"
              @reject="requestRevisionAction('reject', $event)"
              @retry="retryKnowledgeRevision"
            />
            <KnowledgeUploadPanel
              :uploads="knowledgeUploads"
              :loading="knowledgeUploadLoading"
              :error="kbError"
              :note="kbNote"
              :detail="knowledgeUploadDetail"
              :detail-loading="knowledgeUploadDetailLoading"
              :selected-batch-id="selectedKnowledgeUploadId"
              :trace="knowledgeUploadTrace"
              :in-flight="inFlight"
              @refresh="refreshKnowledgeUploads"
              @upload="uploadKnowledge"
              @preview="previewKnowledgeUpload"
              @publish="publishKnowledgeUploadBatch"
              @rollback="rollbackKnowledgeUploadBatch"
              @trace="traceKnowledgeUploadRule"
            />
          </template>

          <ChannelsView
            v-else-if="view === 'channels'"
            :channel="channel"
            :channel-form="channelForm"
            :channel-loading="channelLoading"
            :channel-saving="channelSaving"
            :channel-testing="channelTesting"
            :webhook-testing="webhookTesting"
            @refresh="refreshChannels"
            @save="saveChannel"
            @test="testChannel"
            @test-webhook="testWebhookUrl"
          />

          <StaffView
            v-else-if="view === 'staff'"
            :session="session!"
            :staff="staff"
            :loading="staffLoading"
            :error="staffError"
            @refresh="refreshStaff"
          />

          <ActivateAccountView v-else-if="view === 'activation'" />

          <OperationsView
            v-else-if="view === 'operations'"
            :summary="operations"
            :loading="operationsLoading"
            :error="operationsError"
            @refresh="refreshOperations"
          />

          <QualityView
            v-else
            :quality="quality"
            :quality-loading="qualityLoading"
            :blocked-reason-entries="blockedReasonEntries"
            :audit-action-entries="auditActionEntries"
            :handoff-context-loss-count="handoffContextLossCount"
            @refresh="refreshQuality"
          />
        </div>
      </div>
    </template>

    <ResolveDialog
      v-if="resolveTarget"
      v-model:note="resolveNote"
      :target="resolveTarget"
      :error="resolveError"
      :in-flight="inFlight"
      @close="closeResolve"
      @confirm="confirmResolve"
    />

    <RefundDialog
      v-if="refundTarget"
      v-model:note="refundDialogNote"
      :target="refundTarget"
      :decision="refundDecision"
      :error="refundDialogError"
      :in-flight="refundInFlight"
      @close="closeRefund"
      @confirm="confirmRefund"
    />

    <RevisionConfirmDialog
      v-if="revisionAction"
      :kind="revisionAction.kind"
      :revision-id="revisionAction.revisionId"
      :in-flight="revisionActionInFlight"
      :error="revisionActionError"
      @close="closeRevisionAction"
      @confirm="confirmRevisionAction"
    />

    <FeedbackLayer :items="notices" @dismiss="dismissNotice" />
  </main>
</template>

<style scoped>
.shell {
  height: 100dvh;
  min-height: 640px;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}
.console {
  flex: 1;
  min-height: 0;
  display: grid;
  grid-template-columns: 212px minmax(0, 1fr);
  gap: 0;
  align-items: stretch;
}
.work-area {
  min-width: 0;
  display: grid;
  gap: 16px;
  align-content: start;
  overflow-y: auto;
  padding: 18px 24px 24px;
}
.access-denied {
  min-height: calc(100dvh - 98px);
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 22px;
}
.denied-card {
  width: min(370px, 100%);
  padding: 34px 30px 30px;
  text-align: center;
  display: grid;
  gap: 12px;
  justify-items: center;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  box-shadow: var(--shadow-1);
}
.denied-mark {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--rose-soft);
  color: var(--rose);
  font-size: 18px;
  font-weight: 700;
}
.denied-card h2 {
  margin: 0;
  font-family: var(--serif);
  font-size: var(--text-xl);
  font-weight: 600;
  line-height: var(--leading-tight);
}
.denied-card p { margin: 0; color: var(--ink-2); line-height: 1.65; font-size: 13px; }
.denied-actions { display: grid; width: 100%; gap: 8px; margin-top: 8px; }
.denied-actions button { width: 100%; min-height: 38px; }
.denied-note { color: var(--ink-3); font-size: 12px; text-align: center; margin: 0; }

@media (max-width: 960px) {
  .shell { height: auto; min-height: 100dvh; overflow: visible; }
  .console { grid-template-columns: 1fr; }
  .work-area { overflow: visible; padding: 20px; }
  .access-denied { margin: 24px auto; }
}

@media (max-width: 640px) {
  .work-area { padding: 24px; }
}
</style>

<script setup lang="ts">
/**
 * 渠道会话视图（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>SSE 流、通知权限、提示音与 push 订阅都还在根组件里：它们是**页面级副作用**
 * （一个 SSE 连接、一个 AudioContext），不是这个视图的局部状态。这里只画与发事件。
 * 会话记忆面板（AC-MEM-1 / PR #38）完整保留：摘要、槽位、来源标注、刷新与删除二次确认。
 */
import { computed, ref } from 'vue'
import type { ChannelConversation, CopilotCitation, CopilotSuggestion, ConversationMemory, MemorySlot } from '../api'
import type { Ticket } from '../types'
import { formatTime, shortTicketId } from '../lib/format'
import {
  CHANNEL_EMPTY,
  CHANNEL_INBOX_HINT,
  channelLabel,
  replyActionLabel,
  replyPlaceholder,
} from '../lib/channel'
import {
  conversationDestination,
  conversationHeadline,
  conversationStatusText,
  conversationTraceNote,
  extractOrderNo,
  linkedTicketSummary,
  resolveLinkedTicket,
} from '../lib/conversation'

const reply = defineModel<string>('reply', { required: true })

const emit = defineEmits<{
  refresh: []
  toggleNotifications: []
  toggleSound: []
  select: [id: string]
  takeover: []
  release: []
  reply: []
  rejectDraft: []
  refreshMemory: []
  deleteMemory: []
  openQueue: [ticketId?: string]
}>()

const props = withDefaults(defineProps<{
  conversations: ChannelConversation[]
  selectedConversation: ChannelConversation | null
  selectedConversationId: string
  conversationLoading: boolean
  notificationsEnabled: boolean
  soundEnabled: boolean
  conversationInFlight: string
  memory?: ConversationMemory | null
  memoryLoading?: boolean
  memoryError?: string
  memoryNote?: string
  memoryDeleting?: boolean
  copilot?: CopilotSuggestion | null
  copilotNote?: string
  /** 当前队列读到的真实工单；用于把消息里的工单号关联到现存工单。 */
  tickets?: Ticket[]
}>(), {
  memory: null,
  memoryLoading: false,
  memoryError: '',
  memoryNote: '',
  memoryDeleting: false,
  copilot: null,
  copilotNote: '',
  tickets: () => [],
})

const confirmingDelete = ref(false)
const channelFilter = ref('ALL')
const statusFilter = ref('ALL')
const keyword = ref('')

const CHANNEL_FILTERS = ['ALL', 'feishu', 'web']

function conversationTitle(conversation: ChannelConversation): string {
  const messages = conversation.messages ?? []
  for (let index = messages.length - 1; index >= 0; index -= 1) {
    const text = messages[index].text?.trim()
    if (messages[index].role === 'user' && text) return text
  }
  return conversation.lastMessage?.trim() || '（暂无消息）'
}

const visibleConversations = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return props.conversations.filter((conversation) => {
    if (channelFilter.value !== 'ALL' && conversation.channel !== channelFilter.value) return false
    if (statusFilter.value !== 'ALL' && conversation.status !== statusFilter.value) return false
    if (!q) return true
    const haystack = [
      conversation.customerId,
      conversation.conversationId,
      conversation.lastMessage ?? '',
      conversationTitle(conversation),
      ...(conversation.messages ?? []).map((message) => message.text ?? ''),
    ].join(' ').toLowerCase()
    return haystack.includes(q)
  })
})

const slotEntries = computed<[string, MemorySlot][]>(() =>
  Object.entries(props.memory?.slots ?? {}),
)
const copilotSlotEntries = computed<[string, MemorySlot][]>(() =>
  Object.entries(props.copilot?.slots ?? {}),
)

const linkedByConversation = computed(() => {
  const map = new Map<string, Ticket>()
  for (const conversation of props.conversations) {
    const linked = resolveLinkedTicket(conversation, props.tickets)
    if (linked) map.set(conversation.conversationId, linked)
  }
  return map
})

const linkedTicket = computed(() =>
  resolveLinkedTicket(props.selectedConversation, props.tickets),
)

const selectedOrderNo = computed(() =>
  extractOrderNo(props.selectedConversation, props.memory),
)

const selectedHeadline = computed(() =>
  props.selectedConversation
    ? conversationHeadline(props.selectedConversation, linkedTicket.value, props.memory)
    : '',
)

const selectedDestination = computed(() =>
  props.selectedConversation
    ? conversationDestination(props.selectedConversation, linkedTicket.value)
    : '',
)

const SLOT_LABELS: Record<string, string> = {
  orderNo: '订单号',
  orderStatus: '订单状态',
  refundStatus: '退款状态',
  amountFen: '金额',
  address: '收货地址',
  cpName: '快递公司',
  trackingNo: '运单号',
  logisticsLatest: '最新物流',
  addressVersion: '地址版本',
  refundId: '退款申请号',
  receiverName: '收件人姓名',
  receiverPhone: '收件人手机号',
}

function slotLabel(key: string): string {
  return SLOT_LABELS[key] ?? key
}

function slotSourceLabel(slot: MemorySlot): string {
  if (slot.trusted || slot.source === 'business_query') return '业务查询'
  if (slot.source === 'buyer') return '买家自述'
  return slot.source || '未知来源'
}

function citationLabel(citation: CopilotCitation): string {
  if (citation.kind === 'POLICY') {
    const heading = citation.heading || citation.ruleId
    return `${citation.ruleId || '条款'} · ${heading}${citation.doc ? ` · ${citation.doc}` : ''}`
  }
  return `订单 ${citation.orderNo} · ${citation.field}=${citation.value} · ${citation.source || 'queryOrderDetail'}`
}

function citationKey(citation: CopilotCitation, index: number): string {
  return `${citation.kind}-${citation.ruleId}-${citation.orderNo}-${citation.field}-${index}`
}

function linkedOf(conversation: ChannelConversation): Ticket | null {
  return linkedByConversation.value.get(conversation.conversationId) ?? null
}

function statusText(conversation: ChannelConversation): string {
  return conversationStatusText(linkedOf(conversation))
}

function traceNote(conversation: ChannelConversation): string {
  return conversationTraceNote(conversation, linkedOf(conversation))
}

function messageRole(role: string): string {
  return role === 'user' ? '买家' : role === 'agent' ? '客服' : '系统'
}

function goToQueue(ticketId = '') {
  emit('openQueue', ticketId)
}
</script>

<template>
  <section class="view-panel conversation-page">
    <header class="page-title">
      <div>
        <h1>渠道会话</h1>
        <span>各渠道买家会话留痕，需人工的已落工单</span>
      </div>
      <div class="title-side">
        <div class="head-actions">
          <button class="ghost" type="button" @click="emit('toggleNotifications')">
            {{ notificationsEnabled ? '通知已开启' : '开启浏览器通知' }}
          </button>
          <button class="ghost" type="button" @click="emit('toggleSound')">
            {{ soundEnabled ? '提示音已开' : '开启提示音' }}
          </button>
          <button class="ghost" type="button" :disabled="conversationLoading" @click="emit('refresh')">
            {{ conversationLoading ? '读取中…' : '刷新' }}
          </button>
        </div>
        <span class="count">{{ conversations.length }} 会话</span>
      </div>
    </header>

    <div class="filter-bar">
      <label class="filter-field">渠道
        <select v-model="channelFilter" aria-label="按渠道筛选">
          <option value="ALL">全部渠道</option>
          <option v-for="channel in CHANNEL_FILTERS.filter((item) => item !== 'ALL')" :key="channel" :value="channel">
            {{ channelLabel(channel) }}
          </option>
        </select>
      </label>
      <label class="filter-field">状态
        <select v-model="statusFilter" aria-label="按状态筛选">
          <option value="ALL">全部状态</option>
          <option value="BOT">智能助手</option>
          <option value="AGENT">坐席接管</option>
        </select>
      </label>
      <label class="search-field">
        <span aria-hidden="true">⌕</span>
        <input v-model="keyword" type="search" placeholder="搜索买家、订单号或问题关键词" aria-label="搜索会话" />
      </label>
    </div>
    <p class="hint">{{ CHANNEL_INBOX_HINT }}</p>
    <p v-if="conversationLoading" class="empty">正在读取渠道会话…</p>

    <div v-else class="conversation-layout">
      <section class="conversation-list">
        <header class="card-head">
          <h2>会话</h2>
          <span class="count">{{ visibleConversations.length }}</span>
        </header>
        <p v-if="!visibleConversations.length" class="empty">{{ CHANNEL_EMPTY }}</p>
        <button
          v-for="c in visibleConversations"
          :key="c.conversationId"
          class="conversation-card"
          :class="{ active: selectedConversationId === c.conversationId }"
          type="button"
          @click="emit('select', c.conversationId)"
        >
          <div class="conversation-top">
            <span class="conversation-source">
              <span class="conversation-channel">{{ channelLabel(c.channel) }}</span>
              <span class="conversation-tenant">· 店铺 {{ c.tenantId }}</span>
            </span>
            <span class="conversation-side">
              <span v-if="c.unread" class="unread-pill">{{ c.unread }}</span>
              <time>{{ formatTime(c.lastAt) }}</time>
            </span>
          </div>
          <p class="conversation-last">{{ conversationTitle(c) }}</p>
          <div class="conversation-meta">
            <span>{{ traceNote(c) }}</span>
            <span class="status-pill" :class="{ agent: !!linkedOf(c) }">{{ statusText(c) }}</span>
          </div>
        </button>

        <p class="readonly-note">会话在这里只读留痕。需要人工处理时落一张工单，坐席在工单队列领取、结单，结论回到买家。</p>
        <button class="ghost queue-link" type="button" @click="goToQueue()">去工单队列 →</button>
      </section>

      <aside class="conversation-detail">
        <template v-if="selectedConversation">
          <header class="detail-head">
            <div>
              <p class="eyebrow">渠道会话</p>
              <h2 class="detail-title">{{ selectedHeadline }}</h2>
              <p class="detail-meta">
                {{ channelLabel(selectedConversation.channel) }} · 店铺 {{ selectedConversation.tenantId }}
                · {{ formatTime(selectedConversation.lastAt) }}
              </p>
            </div>
            <span class="status-pill" :class="{ agent: !!linkedTicket }">
              {{ statusText(selectedConversation) }}
            </span>
          </header>

          <div class="conversation-actions">
            <button
              v-if="selectedConversation.status !== 'AGENT'"
              class="primary"
              type="button"
              :disabled="!!conversationInFlight"
              @click="emit('takeover')"
            >
              {{ conversationInFlight.endsWith(':takeover') ? '接管中…' : '接管会话' }}
            </button>
            <button
              v-else
              class="ghost"
              type="button"
              :disabled="!!conversationInFlight"
              @click="emit('release')"
            >
              {{ conversationInFlight.endsWith(':release') ? '释放中…' : '释放回助手' }}
            </button>
            <button class="ghost" type="button" :disabled="conversationLoading" @click="emit('refresh')">刷新</button>
          </div>

          <section class="transcript-box">
            <p class="fact-title">对话留痕（转人工上下文）</p>
            <ol class="conversation-messages">
              <li v-for="(m, index) in selectedConversation.messages" :key="index" :class="m.role">
                <span class="message-role">{{ messageRole(m.role) }}</span>
                <p>{{ m.text }}</p>
              </li>
            </ol>
          </section>

          <section v-if="linkedTicket" class="linked-ticket">
            <div>
              <p class="fact-title">关联工单</p>
              <strong class="mono" :title="linkedTicket.id">
                #{{ shortTicketId(linkedTicket.id) }} · {{ linkedTicketSummary(linkedTicket) }}
              </strong>
              <p>领取与结单在工单队列完成，署名取登录账号。</p>
            </div>
            <button class="ghost" type="button" @click="goToQueue(linkedTicket.id)">查看工单 →</button>
          </section>
          <p v-else class="fine linked-empty">
            尚无关联工单：消息里未出现现存工单号；需要人工处理时落一张工单。
          </p>

          <dl class="conv-facts">
            <div><dt>渠道</dt><dd>{{ channelLabel(selectedConversation.channel) }}</dd></div>
            <div><dt>店铺</dt><dd>{{ selectedConversation.tenantId }}</dd></div>
            <div><dt>订单</dt><dd>{{ selectedOrderNo }}</dd></div>
            <div><dt>去向</dt><dd>{{ selectedDestination }}</dd></div>
          </dl>

          <section class="memory-card" aria-label="会话记忆">
            <header class="memory-head">
              <div>
                <h3>会话记忆</h3>
                <span class="memory-status">{{ memory?.status || 'EMPTY' }}</span>
              </div>
              <button
                class="ghost"
                type="button"
                :disabled="memoryLoading || memoryDeleting"
                @click="emit('refreshMemory')"
              >
                {{ memoryLoading ? '读取中…' : '刷新记忆' }}
              </button>
            </header>
            <p class="fine">仅坐席可见；业务查询结果优先于买家自述与摘要。</p>
            <p v-if="memoryLoading" class="empty">正在读取会话记忆…</p>
            <p v-else-if="memoryError" class="err" role="alert">{{ memoryError }}</p>
            <template v-else-if="memory && !memory.deleted">
              <p v-if="memory.summary" class="memory-summary">{{ memory.summary }}</p>
              <p v-else class="fine">尚无摘要；较早对话被摘要后会显示在这里。</p>
              <dl v-if="slotEntries.length" class="memory-slots">
                <div v-for="([key, slot]) in slotEntries" :key="key" class="memory-slot">
                  <dt>
                    {{ slotLabel(key) }}
                    <span class="slot-source" :class="{ trusted: slot.trusted }">{{ slotSourceLabel(slot) }}</span>
                  </dt>
                  <dd>{{ slot.value }}</dd>
                </div>
              </dl>
              <p v-else class="fine">尚无结构化槽位。</p>
              <div class="memory-delete">
                <button
                  v-if="!confirmingDelete"
                  class="ghost danger"
                  type="button"
                  :disabled="memoryDeleting"
                  @click="confirmingDelete = true"
                >
                  删除摘要
                </button>
                <template v-else>
                  <span>删除后会话可继续，旧摘要与槽位不再使用，并写入审计。</span>
                  <button
                    class="danger"
                    type="button"
                    :disabled="memoryDeleting"
                    @click="confirmingDelete = false; emit('deleteMemory')"
                  >
                    {{ memoryDeleting ? '删除中…' : '确认删除' }}
                  </button>
                  <button class="ghost" type="button" :disabled="memoryDeleting" @click="confirmingDelete = false">
                    取消
                  </button>
                </template>
              </div>
            </template>
            <p v-else-if="memory && memory.deleted" class="fine">摘要与槽位已删除；会话可继续，新的对话不会复活旧摘要。</p>
            <p v-else class="fine">尚无会话记忆；较早对话被摘要后会显示在这里。</p>
            <p v-if="memoryNote" class="memory-note" role="status">{{ memoryNote }}</p>
          </section>

          <div v-if="selectedConversation.status === 'AGENT'" class="conversation-reply">
            <section v-if="copilot" class="copilot-card" aria-label="推荐回复草稿">
              <header class="copilot-head">
                <h3>坐席推荐草稿</h3>
                <span class="memory-status">{{ copilot.degraded ? '暂无推荐/建议' : (copilot.draftId ? '草稿已填入编辑框' : '暂无推荐/建议') }}</span>
              </header>
              <p class="fine">仅坐席可见，需人工编辑确认后发送；系统不会自动发送。</p>
              <p v-if="copilot.summary" class="memory-summary">{{ copilot.summary }}</p>
              <dl v-if="copilotSlotEntries.length" class="memory-slots" aria-label="草稿参考槽位">
                <div v-for="([key, slot]) in copilotSlotEntries" :key="key" class="memory-slot">
                  <dt>
                    {{ slotLabel(key) }}
                    <span class="slot-source" :class="{ trusted: slot.trusted }">{{ slotSourceLabel(slot) }}</span>
                  </dt>
                  <dd>{{ slot.value }}</dd>
                </div>
              </dl>
              <p v-if="copilot.degraded" class="copilot-degraded" role="status">
                暂无推荐/建议（{{ copilot.degradedReason || '草稿不可用' }}），请直接人工撰写。
              </p>
              <template v-else>
                <ul v-if="copilot.citations.length" class="copilot-citations">
                  <li v-for="(citation, index) in copilot.citations" :key="citationKey(citation, index)">
                    {{ citationLabel(citation) }}
                  </li>
                </ul>
                <div class="copilot-actions">
                  <button
                    class="ghost danger"
                    type="button"
                    :disabled="!!conversationInFlight"
                    @click="emit('rejectDraft')"
                  >
                    不采用草稿
                  </button>
                  <span class="fine">不采用将记录拒绝审计，已填入的草稿可清空后人工撰写。</span>
                </div>
              </template>
              <p v-if="copilotNote" class="memory-note" role="status">{{ copilotNote }}</p>
            </section>
            <textarea
              v-model="reply"
              rows="2"
              :placeholder="replyPlaceholder(selectedConversation.channel)"
            ></textarea>
            <button class="primary" type="button" :disabled="!!conversationInFlight" @click="emit('reply')">
              {{ conversationInFlight.endsWith(':reply') ? '发送中…' : replyActionLabel(selectedConversation.channel) }}
            </button>
          </div>
          <p v-else class="fine">接管后可在这里回复；当前由智能助手自动应答。</p>
        </template>
        <p v-else class="empty">选择左侧一个会话查看详情</p>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.conversation-page { gap: 6px; }
.page-title { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.page-title div { display: flex; align-items: baseline; gap: 14px; }
.page-title .title-side { align-items: center; gap: 8px; }
.page-title h1 { margin: 0; font-family: var(--serif); font-size: 23px; font-weight: 600; }
.page-title span { color: var(--ink-3); font-size: 12px; }
.filter-bar { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.filter-field { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--ink-3); }
.filter-field select { min-height: 32px; }
.search-field {
  flex: 1; min-width: 220px;
  display: flex; align-items: center; gap: 7px;
  border: 1px solid var(--line); border-radius: var(--radius-md);
  background: var(--panel); padding: 0 10px; height: 32px; color: var(--ink-3);
}
.search-field:focus-within { border-color: var(--teal); box-shadow: var(--ring); }
.search-field input { flex: 1; min-width: 0; border: none; background: none; padding: 0; font-size: 12px; }
.search-field input:focus { outline: none; box-shadow: none; }
.head-actions { display: flex; gap: 5px; flex-wrap: wrap; }
.head-actions .ghost { min-height: 26px; padding: 0 8px; font-size: 11px; }
.conversation-page > .hint { margin: 0 0 2px; font-size: 11px; }
.conversation-layout {
  display: grid;
  grid-template-columns: minmax(320px, 380px) minmax(0, 1fr);
  gap: 12px;
  align-items: start;
}
.conversation-list, .conversation-detail {
  background: var(--panel); border: 1px solid var(--line);
  border-radius: var(--radius-panel); padding: 12px 14px;
}
.conversation-list { display: grid; gap: 5px; align-content: start; }
.card-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 2px; }
.card-head h2 { margin: 0; font-size: 14px; }
.conversation-card {
  position: relative;
  text-align: left;
  border: 1px solid transparent;
  border-left: 3px solid transparent;
  border-bottom: 1px solid var(--line-2);
  border-radius: 0;
  background: transparent;
  padding: 8px 10px;
  cursor: pointer;
}
.conversation-card:hover { background: var(--panel-2); }
.conversation-card.active { background: var(--panel-active); border-left-color: var(--teal); }
.conversation-top { display: flex; justify-content: space-between; align-items: baseline; gap: 8px; }
.conversation-side { display: inline-flex; align-items: center; gap: 7px; flex: none; }
.conversation-channel { color: var(--teal); font-size: 12px; font-weight: 600; }
.conversation-source { display: inline-flex; align-items: baseline; gap: 5px; min-width: 0; }
.conversation-tenant { color: var(--ink-3); font-size: 11px; white-space: nowrap; }
.conversation-top time { color: var(--ink-3); font-size: 11px; }
.conversation-last {
  margin: 4px 0 5px; color: var(--ink); font-size: 13px; line-height: 1.45;
  overflow-wrap: anywhere;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
}
.conversation-meta { display: flex; justify-content: space-between; align-items: center; gap: 8px; color: var(--ink-3); font-size: 11px; }
.unread-pill {
  min-width: 18px; padding: 0 6px; border-radius: 999px;
  background: var(--rose); color: #fff; font-size: 11px; line-height: 18px; text-align: center;
}
.readonly-note { margin: 8px 0 0; padding-top: 8px; border-top: 1px solid var(--line); color: var(--ink-3); font-size: 11px; line-height: 1.5; }
.queue-link { justify-self: start; min-height: 28px; padding: 3px 10px; font-size: 12px; }
.conversation-detail { display: grid; gap: 5px; align-content: start; padding: 9px 12px; }
.detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
.detail-head .eyebrow { margin-bottom: 2px; font-size: 11px; }
.detail-title { margin: 0; font-family: var(--serif); font-size: 18px; font-weight: 600; line-height: 1.25; }
.detail-meta { margin: 3px 0 0; color: var(--ink-3); font-size: 11px; }
.conversation-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.conversation-actions button { min-height: 26px; padding: 2px 9px; font-size: 11px; }
.transcript-box {
  padding: 6px 9px; border: 1px solid var(--line); border-radius: var(--radius-lg);
  background: var(--panel-2);
}
.fact-title { margin: 0 0 3px; color: var(--ink-3); font-size: 11px; }
.conversation-messages { list-style: none; margin: 0; padding: 0; display: grid; max-height: 86px; overflow-y: auto; }
.conversation-messages li {
  display: grid; grid-template-columns: 42px minmax(0, 1fr); gap: 8px;
  padding: 3px 0; border-bottom: 1px solid var(--line-2);
}
.conversation-messages li:last-child { border-bottom: none; padding-bottom: 0; }
.message-role { color: var(--teal); font-size: 11px; font-weight: 600; }
.conversation-messages li.user .message-role { color: var(--ink); }
.conversation-messages li.system .message-role { color: var(--ink-3); }
.conversation-messages p { margin: 0; font-size: 11.5px; line-height: 1.42; overflow-wrap: anywhere; }
.linked-ticket {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding: 6px 9px; border: 1px solid var(--line); border-left: 3px solid var(--teal);
  border-radius: var(--radius-lg); background: var(--panel-2);
}
.linked-ticket strong { font-size: 12px; }
.linked-ticket p:last-child { margin: 2px 0 0; color: var(--ink-3); font-size: 10.5px; }
.linked-ticket .ghost { flex: none; min-height: 24px; padding: 1px 9px; font-size: 11px; }
.linked-empty { margin: 0; font-size: 11px; }
.conv-facts {
  margin: 0; padding: 4px 0 0; border-top: 1px solid var(--line);
  display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 8px;
}
.conv-facts dt { color: var(--ink-3); font-size: 10px; }
.conv-facts dd { margin: 1px 0 0; font-size: 11.5px; overflow-wrap: anywhere; }
.conversation-reply {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 8px;
  border-top: 1px solid var(--line); padding-top: 5px;
}
.conversation-reply textarea { width: 100%; box-sizing: border-box; resize: vertical; min-height: 36px; font-size: 11.5px; }
.conversation-reply button { justify-self: start; min-height: 28px; padding: 2px 9px; font-size: 11px; }
.copilot-card { grid-column: 1 / -1; padding: 6px 9px; border: 1px solid var(--line); border-radius: var(--radius-lg); background: var(--bg); }
.copilot-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.copilot-head h3 { margin: 0; font-size: 12px; }
.copilot-degraded { margin: 4px 0 0; color: var(--rose); font-size: 11px; }
.copilot-citations { margin: 4px 0; padding-left: 16px; display: grid; gap: 2px; font-size: 10.5px; color: var(--ink-3); }
.copilot-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 4px; }
.copilot-actions button { min-height: 24px; padding: 1px 9px; font-size: 11px; }

/* 会话记忆面板：沿用 AC-MEM-1 的全部接线与文案，仅按暖纸卡片密度重排。 */
.memory-card { padding: 6px 9px; border: 1px solid var(--line); border-radius: var(--radius-lg); background: var(--bg); }
.memory-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.memory-head > div { display: flex; align-items: baseline; gap: 8px; }
.memory-head h3 { margin: 0; font-size: 12px; }
.memory-head .ghost { min-height: 22px; padding: 0 7px; font-size: 10.5px; }
.memory-status { color: var(--ink-3); font-size: 10px; letter-spacing: .04em; }
.memory-card .fine { margin: 2px 0 0; font-size: 10.5px; }
.memory-summary { margin: 3px 0 0; padding: 4px 7px; border-radius: var(--radius-md); background: var(--panel);
  font-size: 11.5px; line-height: 1.4; white-space: pre-wrap; overflow-wrap: anywhere; }
.memory-slots { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 4px; margin: 4px 0 0; }
.memory-slot { padding: 3px 6px; border: 1px solid var(--line-2); border-radius: var(--radius-md); background: var(--panel); min-width: 0; }
.memory-slot dt { display: flex; align-items: center; justify-content: space-between; gap: 3px; color: var(--ink-3); font-size: 9.5px; white-space: nowrap; }
.memory-slot dd { margin: 1px 0 0; color: var(--ink); font-size: 10.5px; line-height: 1.3; overflow-wrap: anywhere; }
.slot-source { padding: 0 5px; border-radius: 999px; background: var(--amber-soft); color: var(--amber-ink); font-size: 9px; white-space: nowrap; }
.slot-source.trusted { background: var(--teal-soft); color: var(--teal); }
.memory-delete { display: flex; align-items: center; flex-wrap: wrap; gap: 5px; margin-top: 3px;
  padding-top: 3px; border-top: 1px solid var(--line-2); color: var(--ink-2); font-size: 10.5px; }
.memory-delete button { min-height: 22px; padding: 0 7px; font-size: 10.5px; }
.memory-delete button.danger, button.ghost.danger { color: var(--rose); border-color: var(--rose); }
.memory-note { margin: 4px 0 0; color: var(--teal); font-size: 11px; }

@media (max-width: 960px) {
  .conversation-layout { grid-template-columns: 1fr; }
  .conversation-list { min-height: 0; }
  .conv-facts { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>

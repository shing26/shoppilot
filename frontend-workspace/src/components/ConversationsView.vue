<script setup lang="ts">
/**
 * 渠道会话视图（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>SSE 流、通知权限、提示音与 push 订阅都还在根组件里：它们是**页面级副作用**
 * （一个 SSE 连接、一个 AudioContext），不是这个视图的局部状态。这里只画与发事件。
 */
import { CONVERSATION_STATUS_LABEL, labelOf } from 'frontend-shared'
import { computed, ref } from 'vue'
import type { ChannelConversation, ConversationMemory, MemorySlot } from '../api'
import { formatTime } from '../lib/format'
import {
  CHANNEL_EMPTY,
  CHANNEL_INBOX_HINT,
  channelLabel,
  replyActionLabel,
  replyPlaceholder,
} from '../lib/channel'

const reply = defineModel<string>('reply', { required: true })

const emit = defineEmits<{
  refresh: []
  toggleNotifications: []
  toggleSound: []
  select: [id: string]
  takeover: []
  release: []
  reply: []
  refreshMemory: []
  deleteMemory: []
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
}>(), {
  memory: null,
  memoryLoading: false,
  memoryError: '',
  memoryNote: '',
  memoryDeleting: false,
})

const confirmingDelete = ref(false)

const slotEntries = computed<[string, MemorySlot][]>(() =>
  Object.entries(props.memory?.slots ?? {}),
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
</script>

<template>
  <section class="view-panel conversation-panel">
    <div class="pane-head">
      <h2>渠道会话</h2>
      <div class="channel-head-actions">
        <button class="ghost" type="button" @click="emit('toggleNotifications')">
          {{ notificationsEnabled ? '通知已开启' : '开启浏览器通知' }}
        </button>
        <button class="ghost" type="button" @click="emit('toggleSound')">
          {{ soundEnabled ? '提示音已开' : '开启提示音' }}
        </button>
        <button class="ghost" type="button" :disabled="conversationLoading" @click="emit('refresh')">
          {{ conversationLoading ? '读取中…' : '刷新会话' }}
        </button>
      </div>
    </div>
    <p class="hint">{{ CHANNEL_INBOX_HINT }}</p>
    <p v-if="conversationLoading" class="empty">正在读取渠道会话…</p>

    <div v-else class="conversation-layout">
      <section class="conversation-list">
        <p v-if="!conversations.length" class="empty">{{ CHANNEL_EMPTY }}</p>
        <button
          v-for="c in conversations"
          :key="c.conversationId"
          class="conversation-card"
          :class="{ active: selectedConversationId === c.conversationId }"
          type="button"
          @click="emit('select', c.conversationId)"
        >
          <div class="conversation-top">
            <span class="conversation-channel">{{ channelLabel(c.channel) }}</span>
            <span class="conversation-tags">
              <span v-if="c.unread" class="unread-pill">{{ c.unread }}</span>
              <span class="status-pill" :class="{ agent: c.status === 'AGENT' }">{{ labelOf(CONVERSATION_STATUS_LABEL, c.status) }}</span>
            </span>
          </div>
          <p class="conversation-last">{{ c.lastMessage || '（暂无消息）' }}</p>
          <div class="conversation-meta">
            <span>{{ c.customerId }}</span>
            <time>{{ formatTime(c.lastAt) }}</time>
          </div>
          <p v-if="c.assignee" class="conversation-owner">坐席 {{ c.assignee }}</p>
        </button>
      </section>

      <aside class="conversation-detail">
        <template v-if="selectedConversation">
          <header class="conversation-detail-head">
            <div>
              <p class="eyebrow">{{ channelLabel(selectedConversation.channel) }} · {{ selectedConversation.customerId }}</p>
              <h2 class="mono">{{ selectedConversation.conversationId }}</h2>
            </div>
            <span class="status-pill" :class="{ agent: selectedConversation.status === 'AGENT' }">
              {{ selectedConversation.status === 'AGENT' ? '坐席接管' : '智能助手' }}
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

          <ol class="conversation-messages">
            <li v-for="(m, index) in selectedConversation.messages" :key="index" :class="m.role">
              <div class="message-head">
                <span>{{ m.role === 'user' ? '买家' : m.role === 'agent' ? '坐席' : '助手' }}</span>
                <time>{{ formatTime(m.at) }}</time>
              </div>
              <p>{{ m.text }}</p>
            </li>
          </ol>

          <div v-if="selectedConversation.status === 'AGENT'" class="conversation-reply">
            <textarea
              v-model="reply"
              rows="3"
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
.channel-head-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.conversation-layout { display: grid; grid-template-columns: 320px minmax(0, 1fr); gap: 14px; align-items: start; }
.conversation-list { display: grid; gap: 8px; }
.conversation-card { text-align: left; border: 1px solid var(--line); border-radius: var(--radius-md); background: var(--panel);
  padding: 10px 12px; cursor: pointer; font: inherit; }
.conversation-card:hover { border-color: var(--teal-line); }
.conversation-card.active { border-color: var(--teal); box-shadow: 0 0 0 1px var(--teal) inset; background: var(--panel-active); }
.conversation-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.conversation-channel { color: var(--ink-3); font-size: 12px; text-transform: uppercase; letter-spacing: .04em; }
.conversation-last { margin: 6px 0; color: var(--ink-2); font-size: 13px; line-height: 1.45; overflow-wrap: anywhere;
  display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
.conversation-meta { display: flex; justify-content: space-between; gap: 8px; color: var(--ink-3); font-size: 12px; }
.conversation-owner { margin: 6px 0 0; color: var(--amber-ink); font-size: 12px; }
.conversation-detail { border: 1px solid var(--line); border-radius: var(--radius-md); background: var(--panel); padding: 14px; }
.conversation-detail-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.conversation-detail-head h2 { margin: 2px 0 0; font-size: 13px; }
.conversation-actions { display: flex; gap: 8px; flex-wrap: wrap; margin: 12px 0; }
.conversation-messages { list-style: none; margin: 0; padding: 10px 0 0; display: grid; gap: 8px;
  border-top: 1px solid var(--line-2); max-height: 360px; overflow: auto; }
.conversation-messages li { padding: 8px 10px; border-radius: var(--radius-md); background: var(--bg); max-width: 86%; }
.conversation-messages li.user { justify-self: end; background: var(--teal-soft); }
.conversation-messages li.agent { background: var(--amber-soft); }
.message-head { display: flex; gap: 8px; justify-content: space-between; color: var(--ink-3); font-size: 12px; margin-bottom: 3px; }
.conversation-messages p { margin: 0; font-size: 13px; line-height: 1.55; overflow-wrap: anywhere; }
.conversation-reply { margin-top: 12px; border-top: 1px solid var(--line-2); padding-top: 12px; }
.conversation-reply textarea { width: 100%; box-sizing: border-box; padding: 8px 10px; border: 1px solid var(--line);
  border-radius: var(--radius-md); font: inherit; resize: vertical; margin-bottom: 8px; }
.conversation-reply textarea:focus { outline: none; border-color: var(--teal); box-shadow: 0 0 0 3px var(--teal-soft); }
.conversation-tags { display: flex; align-items: center; gap: 6px; }
.unread-pill { min-width: 18px; padding: 0 6px; border-radius: 999px; background: var(--rose); color: #fff;
  font-size: 12px; line-height: 18px; text-align: center; }
.memory-card { margin: 12px 0; padding: 12px; border: 1px solid var(--line); border-radius: var(--radius-md);
  background: var(--bg); }
.memory-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
.memory-head h3 { margin: 0; font-size: 13px; }
.memory-status { display: inline-block; margin-top: 3px; color: var(--ink-3); font-size: 11px; letter-spacing: .04em; }
.memory-summary { margin: 10px 0 0; padding: 10px; border-radius: var(--radius-md); background: var(--panel);
  font-size: 13px; line-height: 1.55; white-space: pre-wrap; overflow-wrap: anywhere; }
.memory-slots { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 8px; margin: 10px 0 0; }
.memory-slot { padding: 8px 10px; border: 1px solid var(--line-2); border-radius: var(--radius-md); background: var(--panel); }
.memory-slot dt { display: flex; align-items: center; justify-content: space-between; gap: 6px; color: var(--ink-3);
  font-size: 11px; }
.memory-slot dd { margin: 4px 0 0; color: var(--ink); font-size: 13px; line-height: 1.45; overflow-wrap: anywhere; }
.slot-source { padding: 1px 6px; border-radius: 999px; background: var(--amber-soft); color: var(--amber-ink);
  font-size: 10px; white-space: nowrap; }
.slot-source.trusted { background: var(--teal-soft); color: var(--teal); }
.memory-delete { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 10px;
  padding-top: 10px; border-top: 1px solid var(--line-2); color: var(--ink-2); font-size: 12px; }
.memory-delete button.danger, button.ghost.danger { color: var(--rose); border-color: var(--rose); }
.memory-note { margin: 8px 0 0; color: var(--teal); font-size: 12px; }

@media (max-width: 960px) {
  .conversation-layout { grid-template-columns: 1fr; }
}
</style>

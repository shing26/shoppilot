<script setup lang="ts">
/**
 * 侧栏「订单 / 工单 / 售后进度」（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>只读展示 + 发事件：刷新、切换标签、点订单去问、点工单开抽屉都由 `App.vue` 执行。
 * 会话记忆仍是服务端与根组件的状态，这一层不缓存或改写订单/工单事实。
 */
import { computed } from 'vue'
import { countLabel, shortTicketId } from 'frontend-shared'
import type { MyOrder, OrderDetail, OrderLogistics } from '../api'
import { STATUS_LABEL, type Ticket } from '../types'
import { formatTime, slaText } from '../lib/format'
import OrderCard from './OrderCard.vue'

const sideTab = defineModel<'orders' | 'tickets'>('sideTab', { required: true })
const showAllOrders = defineModel<boolean>('showAllOrders', { required: true })
const showAllTickets = defineModel<boolean>('showAllTickets', { required: true })

const props = defineProps<{
  orders: MyOrder[]
  tickets: Ticket[]
  ordersLoading: boolean
  ticketsLoading: boolean
  orderError: string
  ticketError: string
  now: number
  expandedOrderNo: string
  orderDetail: OrderDetail | null
  orderLogistics: OrderLogistics | null
  orderDetailLoading: boolean
  orderDetailError: string
  orderContextNo: string
}>()

const emit = defineEmits<{
  refreshOrders: []
  refreshTickets: []
  toggleOrder: [orderNo: string]
  askOrder: [order: MyOrder]
  openTicket: [ticket: Ticket]
  openSession: []
}>()

const visibleOrders = computed(() => (showAllOrders.value ? props.orders : props.orders.slice(0, 2)))
const visibleTickets = computed(() => (showAllTickets.value ? props.tickets : props.tickets.slice(0, 4)))
const nextTicket = computed(() => props.tickets[0] ?? null)

function pickTab(tab: 'orders' | 'tickets') {
  sideTab.value = tab
}

function toggleOrders() {
  showAllOrders.value = !showAllOrders.value
}

function toggleTickets() {
  showAllTickets.value = !showAllTickets.value
}

function refreshActive() {
  if (sideTab.value === 'orders') emit('refreshOrders')
  else emit('refreshTickets')
}
</script>

<template>
  <section class="side-activity">
    <div class="side-tabbar">
      <div class="side-tabs" role="tablist" aria-label="订单与工单">
        <button
          class="side-tab"
          :class="{ active: sideTab === 'orders' }"
          type="button"
          role="tab"
          :aria-selected="sideTab === 'orders'"
          @click="pickTab('orders')"
        >
          订单<span class="tab-count">{{ countLabel(orders.length) }}</span>
        </button>
        <button
          class="side-tab"
          :class="{ active: sideTab === 'tickets' }"
          type="button"
          role="tab"
          :aria-selected="sideTab === 'tickets'"
          @click="pickTab('tickets')"
        >
          工单<span class="tab-count">{{ countLabel(tickets.length) }}</span>
        </button>
      </div>
    </div>

    <template v-if="sideTab === 'orders'">
      <div class="section-head">
        <h2>最近订单</h2>
        <span class="head-links">
          <button
            v-if="orders.length > 2"
            class="link"
            type="button"
            @click="toggleOrders"
          >
            {{ showAllOrders ? '收起' : '查看全部订单' }}
          </button>
          <button class="link" type="button" :disabled="ordersLoading" @click="emit('refreshOrders')">刷新</button>
        </span>
      </div>
      <p v-if="orderError" class="err">{{ orderError }}</p>
      <p v-else-if="ordersLoading" class="empty">正在读取订单…</p>
      <div v-else-if="orders.length" class="order-list">
        <OrderCard
          v-for="order in visibleOrders"
          :key="order.orderNo"
          :order="order"
          :expanded="expandedOrderNo === order.orderNo"
          :detail="expandedOrderNo === order.orderNo ? orderDetail : null"
          :logistics="expandedOrderNo === order.orderNo ? orderLogistics : null"
          :loading="expandedOrderNo === order.orderNo && orderDetailLoading"
          :error="expandedOrderNo === order.orderNo ? orderDetailError : ''"
          @toggle="emit('toggleOrder', order.orderNo)"
          @ask="emit('askOrder', order)"
        />
      </div>
      <p v-else class="empty">你还没有订单</p>

      <section class="aftercare-progress">
        <header class="progress-head">
          <div>
            <strong>售后进度</strong>
            <span v-if="nextTicket" class="mono">工单 #{{ shortTicketId(nextTicket.id) }}</span>
          </div>
          <span v-if="nextTicket" class="status-pill">{{ STATUS_LABEL[nextTicket.status] ?? nextTicket.status }}</span>
        </header>
        <template v-if="nextTicket">
          <ol class="progress-steps" :aria-label="'工单 ' + nextTicket.id + ' 售后进度'">
            <li class="done"><i></i><span>买家提交</span></li>
            <li :class="{ done: !!nextTicket.assignee }"><i></i><span>坐席领取</span></li>
            <li :class="{ done: nextTicket.status === 'RESOLVED' }"><i></i><span>处理结论</span></li>
          </ol>
          <p>
            <template v-if="nextTicket.status === 'RESOLVED'">处理已完成，结论已回到买家。</template>
            <template v-else-if="nextTicket.assignee">坐席已领取，结论会回到这里；</template>
            <template v-else>等待坐席领取，当前 {{ slaText(nextTicket, now) }}。</template>
            <button class="link inline-link" type="button" @click="emit('openTicket', nextTicket)">查看处理记录 →</button>
          </p>
        </template>
        <p v-else class="empty">转人工后，售后进度会在这里更新。</p>
      </section>
    </template>

    <template v-else>
      <div class="section-head">
        <h2>售后工单</h2>
        <button class="link" type="button" :disabled="ticketsLoading" @click="refreshActive">刷新</button>
      </div>
      <p v-if="ticketError" class="err">{{ ticketError }}</p>
      <p v-else-if="ticketsLoading" class="empty">正在读取…</p>
      <div v-else-if="tickets.length" class="ticket-list">
        <article
          v-for="t in visibleTickets"
          :key="t.id"
          class="ticket-card clickable"
          role="button"
          tabindex="0"
          @click="emit('openTicket', t)"
          @keyup.enter="emit('openTicket', t)"
        >
          <div class="ticket-top">
            <strong class="mono ticket-number" :title="'工单号 ' + t.id">#{{ shortTicketId(t.id) }}</strong>
            <span class="status-pill">{{ STATUS_LABEL[t.status] ?? t.status }}</span>
          </div>
          <p class="ticket-query">{{ t.userQuery }}</p>
          <p class="ticket-time">{{ formatTime(t.createdAt) }} · {{ t.assignee ?? '等待领取' }}</p>
        </article>
      </div>
      <p v-else class="empty">你还没有需要人工处理的工单</p>
      <button v-if="tickets.length > 4" class="link side-more" type="button" @click="toggleTickets">
        {{ showAllTickets ? '收起' : '查看全部工单' }}
      </button>
    </template>

    <button class="link session-detail" type="button" @click="emit('openSession')">会话详情 →</button>
  </section>
</template>

<style scoped>
.side-activity { display: grid; gap: 8px; align-content: start; }
.side-activity .link,
.side-activity :deep(.link) { min-height: 0; line-height: 1.45; }
.side-tabbar {
  display: flex;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel);
  padding: 3px;
}
.side-tabs { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); width: 100%; gap: 4px; }
.side-tab {
  min-height: 30px;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-3);
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  font-size: 12px;
}
.side-tab.active {
  color: var(--ink);
  background: var(--panel-2);
  border-color: var(--line);
  font-weight: 600;
}
.tab-count { color: var(--ink-3); font-size: 10px; font-variant-numeric: tabular-nums; }
.section-head { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; }
.head-links { display: inline-flex; align-items: baseline; gap: 10px; }
.section-head h2 { margin: 0; font-size: 12px; font-weight: 600; }
.section-head .link { font-size: 11px; }
.side-more { justify-self: center; font-size: 11px; }
.order-list { display: grid; gap: 6px; }
.order-list :deep(.order-card) {
  border-color: var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel);
  padding: 8px 12px;
}
.order-list :deep(.order-top strong) { font-family: var(--font); font-size: 13px; font-weight: 600; }
.order-list :deep(.order-top .pill) { font-size: 10px; }
.order-list :deep(.order-meta) { margin-top: 3px; font-size: 11px; }
.order-list :deep(.order-meta strong) { font-size: 12px; }
.order-list :deep(.order-foot) { margin-top: 4px; font-size: 11px; }
.order-list :deep(.order-ask) { margin-top: 2px; font-size: 11px; }
.aftercare-progress {
  padding: 9px 13px;
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  background: var(--panel);
}
.progress-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.progress-head > div { min-width: 0; display: grid; gap: 2px; }
.progress-head strong { font-size: 12px; }
.progress-head .mono { color: var(--ink-3); font-size: 10px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.progress-head .status-pill { font-size: 10px; padding: 1px 7px; color: var(--amber-ink); background: var(--amber-soft); border-color: var(--amber-line); }
.progress-steps {
  list-style: none;
  margin: 9px 0 6px;
  padding: 0;
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  position: relative;
}
.progress-steps::before {
  content: '';
  position: absolute;
  top: 5px;
  left: 16%;
  right: 16%;
  height: 2px;
  background: var(--line);
}
.progress-steps li { position: relative; display: grid; justify-items: center; gap: 5px; color: var(--ink-3); font-size: 10px; }
.progress-steps i {
  width: 10px; height: 10px; border-radius: 50%;
  background: var(--panel); border: 2px solid var(--line); z-index: 1;
}
.progress-steps li.done i { background: var(--teal); border-color: var(--teal); }
.progress-steps li.done { color: var(--ink-2); }
.aftercare-progress > p { margin: 0; color: var(--ink-3); font-size: 10px; line-height: 1.5; }
.inline-link { margin-left: 2px; font-size: 10px; color: var(--teal); }
.ticket-list { display: grid; gap: 8px; }
.ticket-card {
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel);
  padding: 11px 14px;
  cursor: pointer;
}
.ticket-top { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.ticket-number { font-size: 11px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.ticket-query { margin: 6px 0 4px; font-size: 12px; line-height: 1.45; }
.ticket-time { margin: 0; color: var(--ink-3); font-size: 10px; }
.session-detail {
  justify-self: stretch;
  text-align: left;
  border-top: 1px solid var(--line);
  padding-top: 6px;
  font-size: 11px;
}
@media (max-width: 640px) {
  .side-tab { min-height: 40px; }
  .session-detail { min-height: 40px; }
}
</style>

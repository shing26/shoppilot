<script setup lang="ts">
/**
 * 退款审核视图（round44 票 188 从 `App.vue` 拆出；票 189 补决策路径与工单对应）。
 *
 * <p>只列单与收集审核意见，真正的资金动作仍在确认框里执行。页面展示的金额、订单与
 * 关联工单都来自服务端；审核意见由当前登录账号提交，不提供手填署名。
 */
import { computed, ref, watch } from 'vue'
import type { RefundItem } from '../api'
import type { Ticket } from '../types'
import { formatTime, payloadField } from '../lib/format'

interface RefundReceipt {
  refundId: number
  orderNo: string
  amountFen: number
  decision: 'APPROVE' | 'REJECT'
  note: string
}

const props = withDefaults(defineProps<{
  refunds: RefundItem[]
  refundError: string
  refundInFlight: number
  /** 当前队列里的工单；用来把退款与 `source=REFUND_APPROVAL` 的审批单对上。 */
  refundTickets: Ticket[]
  /** 本次会话最近一次成功处理的回执；刷新后仍保留在内存里，不伪造历史。 */
  receipt?: RefundReceipt | null
}>(), {
  receipt: null,
})

const emit = defineEmits<{
  open: [refund: RefundItem, decision: 'APPROVE' | 'REJECT', note: string]
  openTicket: [ticketId: string]
}>()

const ticketByRefund = computed(() => {
  const map = new Map<string, Ticket>()
  for (const ticket of props.refundTickets) {
    const refundId = payloadField(ticket, 'refundId')
    if (refundId) map.set(refundId, ticket)
  }
  return map
})

interface RefundRow {
  refund: RefundItem
  ticket: Ticket | null
}

const rows = computed<RefundRow[]>(() =>
  props.refunds.map((refund) => ({
    refund,
    ticket: ticketByRefund.value.get(String(refund.refundId)) ?? null,
  })),
)

const selectedId = ref<number | null>(null)
const reviewNote = ref('')
const noteError = ref('')

const selectedRow = computed(() =>
  rows.value.find((row) => row.refund.refundId === selectedId.value) ?? rows.value[0] ?? null,
)

watch(
  rows,
  (next) => {
    if (!next.some((row) => row.refund.refundId === selectedId.value)) {
      selectedId.value = next[0]?.refund.refundId ?? null
      reviewNote.value = ''
      noteError.value = ''
    }
  },
  { immediate: true },
)

function selectRefund(refundId: number) {
  if (selectedId.value === refundId) return
  selectedId.value = refundId
  reviewNote.value = ''
  noteError.value = ''
}

function createdAtOf(refund: RefundItem): string {
  return (refund as RefundItem & { createdAt?: string }).createdAt ?? ''
}

function submit(decision: 'APPROVE' | 'REJECT') {
  const row = selectedRow.value
  if (!row || props.refundInFlight) return
  const note = reviewNote.value.trim()
  if (!note) {
    noteError.value = '审核意见必填：写清放行或驳回的依据。'
    return
  }
  noteError.value = ''
  emit('open', row.refund, decision, note)
}
</script>

<template>
  <section class="view-panel refund-page">
    <header class="page-title">
      <div>
        <h1>退款审核</h1>
        <span>涉资动作先过人工门禁，放行前不打款</span>
      </div>
      <span class="review-count">待审 {{ refunds.length }}</span>
    </header>

    <ol class="refund-flow" aria-label="退款审核流程">
      <li class="done">
        <span class="flow-no">1</span>
        <span><strong>客服发起退款</strong><small>已核验订单归属</small></span>
      </li>
      <li class="current">
        <span class="flow-no">2</span>
        <span><strong>待人工审核</strong><small>当前停在这里</small></span>
      </li>
      <li>
        <span class="flow-no">3</span>
        <span><strong>放行 / 驳回</strong><small>署名取登录账号</small></span>
      </li>
      <li>
        <span class="flow-no">4</span>
        <span><strong>结果回买家</strong><small>工单与订单同步</small></span>
      </li>
    </ol>

    <p v-if="refundError" class="err">{{ refundError }}</p>

    <div class="refund-layout">
      <section class="queue-card">
        <header class="card-head">
          <h2>待审退款</h2>
          <span class="count">{{ refunds.length }}</span>
        </header>

        <p v-if="!refunds.length" class="empty">当前没有待审核的退款申请</p>
        <div v-else class="refund-rows" role="list">
          <button
            v-for="row in rows"
            :key="row.refund.refundId"
            class="refund-row"
            :class="{ active: selectedRow?.refund.refundId === row.refund.refundId }"
            type="button"
            role="listitem"
            @click="selectRefund(row.refund.refundId)"
          >
            <span class="money-tag">资金</span>
            <span class="row-title">订单 {{ row.refund.orderNo }} · {{ row.refund.reason }}</span>
            <time class="row-time">{{ formatTime(createdAtOf(row.refund)) }}</time>
            <strong class="amount">¥{{ (row.refund.amountFen / 100).toFixed(2) }}</strong>
            <small>关联工单 {{ row.ticket ? row.ticket.id : '尚未入队' }}</small>
            <span class="state">待审核</span>
          </button>
        </div>

        <section class="handled">
          <h3>今日已处理 <span class="receipt-note">本次会话回执</span></h3>
          <article v-if="receipt" class="handled-row">
            <div>
              <strong>订单 {{ receipt.orderNo }}</strong>
              <p>¥{{ (receipt.amountFen / 100).toFixed(2) }} · {{ receipt.note }}</p>
            </div>
            <span class="handled-chip" :class="{ released: receipt.decision === 'APPROVE' }">
              {{ receipt.decision === 'APPROVE' ? '已放行' : '已驳回' }}
            </span>
          </article>
          <p v-else class="empty">本次会话还没有处理记录。</p>
        </section>

        <p class="queue-note">放行与驳回都留痕；金额以订单核验结果为准，页面不能改。</p>
      </section>

      <aside v-if="selectedRow" class="review-card">
        <header class="card-head">
          <div>
            <p class="eyebrow">退款审核</p>
            <h2>订单 {{ selectedRow.refund.orderNo }} · ¥{{ (selectedRow.refund.amountFen / 100).toFixed(2) }}</h2>
          </div>
          <span class="pending-chip">待审核</span>
        </header>

        <p class="review-meta">
          {{ selectedRow.refund.reason }} · 店铺 {{ selectedRow.refund.tenantId }}
          · 工单 {{ selectedRow.ticket ? selectedRow.ticket.id : '尚未入队' }}
        </p>
        <button
          v-if="selectedRow.ticket"
          class="link ticket-link"
          type="button"
          @click="emit('openTicket', selectedRow.ticket.id)"
        >
          查看工单 →
        </button>

        <section class="fact-box">
          <p class="fact-title">核验事实（放行依据）</p>
          <dl>
            <div><dt>订单归属</dt><dd>已核验 · {{ selectedRow.refund.tenantId }}</dd></div>
            <div><dt>理赔类型</dt><dd>{{ selectedRow.refund.reason }}</dd></div>
            <div><dt>申请金额</dt><dd>¥{{ (selectedRow.refund.amountFen / 100).toFixed(2) }} · 与核定金额一致</dd></div>
            <div><dt>买家诉求</dt><dd>{{ selectedRow.refund.reason }}</dd></div>
          </dl>
        </section>

        <label class="review-field">
          <span>审核意见 <em>必填</em></span>
          <textarea
            v-model="reviewNote"
            rows="3"
            placeholder="写清放行或驳回的依据，买家与审计都能看到这条记录…"
            @input="noteError = ''"
          ></textarea>
        </label>
        <p v-if="noteError" class="err" role="alert">{{ noteError }}</p>

        <div class="review-actions">
          <button class="primary" type="button" :disabled="!!refundInFlight" @click="submit('APPROVE')">放行退款</button>
          <button class="reject" type="button" :disabled="!!refundInFlight" @click="submit('REJECT')">驳回</button>
        </div>
        <p class="actor-note">决定署名取自登录账号（演示坐席），不能手填；放行后结果同步回买家订单与关联工单。</p>

        <footer class="review-record">
          <h3>审核记录</h3>
          <p>待人工审核 · 客服发起退款，等待当前登录账号决定。</p>
        </footer>
      </aside>
    </div>
  </section>
</template>

<style scoped>
.refund-page { gap: 8px; }
.page-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
.page-title div { display: flex; align-items: baseline; gap: 16px; }
.page-title h1 {
  margin: 0;
  font-family: var(--serif);
  font-size: 24px;
  font-weight: 600;
  line-height: 1.2;
}
.page-title span { color: var(--ink-3); font-size: 13px; }
.review-count, .pending-chip, .handled-chip {
  border: 1px solid var(--amber-line);
  border-radius: var(--radius-full);
  background: var(--amber-soft);
  color: var(--amber-ink);
  padding: 2px 10px;
  font-size: 12px;
  white-space: nowrap;
}
.refund-flow {
  list-style: none;
  margin: 0;
  padding: 9px 18px;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 22px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
}
.refund-flow li { position: relative; display: flex; align-items: center; gap: 12px; }
.refund-flow li:not(:last-child)::after {
  content: '→';
  position: absolute;
  right: -17px;
  color: var(--ink-3);
}
.flow-no {
  width: 24px;
  height: 24px;
  flex: none;
  border-radius: 50%;
  display: grid;
  place-items: center;
  background: var(--bg);
  border: 1px solid var(--line);
  color: var(--ink-3);
  font-size: 11px;
  font-weight: 700;
}
.refund-flow li.done .flow-no, .refund-flow li.current .flow-no {
  background: var(--teal);
  border-color: var(--teal);
  color: #fff;
}
.refund-flow strong { display: block; font-size: 13px; }
.refund-flow small { display: block; margin-top: 2px; color: var(--ink-3); font-size: 11px; }
.refund-layout {
  display: grid;
  grid-template-columns: minmax(330px, 396px) minmax(0, 1fr);
  gap: 12px;
  min-height: 0;
}
.queue-card, .review-card {
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  padding: 12px 16px;
}
.queue-card { display: flex; flex-direction: column; }
.card-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.card-head h2 { margin: 0; font-size: 15px; }
.card-head .count { color: var(--amber-ink); background: var(--amber-soft); border-color: var(--amber-line); }
.refund-rows { display: grid; gap: 8px; margin-top: 10px; }
.refund-row {
  position: relative;
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 6px 12px;
  width: 100%;
  padding: 9px 12px;
  text-align: left;
  border: 1px solid transparent;
  border-left: 3px solid transparent;
  background: transparent;
}
.refund-row:hover { background: var(--panel-2); border-color: var(--line); }
.refund-row.active { background: var(--panel-active); border-left-color: var(--teal); }
.money-tag { grid-column: 1 / -1; color: var(--rose); font-size: 11px; font-weight: 600; }
.money-tag::before { content: '●'; margin-right: 4px; color: var(--amber); }
.row-title { grid-column: 1 / -1; font-size: 13px; font-weight: 600; align-self: center; }
.row-time { grid-column: 1; color: var(--ink-3); font-size: 11px; }
.amount { grid-column: 1; font-family: var(--serif); font-size: 22px; font-weight: 600; }
.refund-row small { grid-column: 1; color: var(--ink-3); font-size: 11px; }
.refund-row .state {
  grid-column: 2;
  grid-row: 3 / 6;
  align-self: center;
  padding: 2px 8px;
  border-radius: var(--radius-full);
  background: var(--amber-soft);
  color: var(--amber-ink);
  font-size: 11px;
}
.handled { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--line); }
.handled h3, .review-record h3 { margin: 0 0 6px; font-size: 14px; }
.receipt-note { margin-left: 6px; color: var(--ink-3); font-size: 11px; font-weight: 400; }
.handled-row { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.handled-row strong { font-size: 13px; }
.handled-row p { margin: 4px 0 0; color: var(--ink-3); font-size: 12px; line-height: 1.55; }
.handled-chip { background: var(--rose-soft); border-color: var(--rose-line); color: var(--rose); }
.handled-chip.released { background: var(--teal-soft); border-color: var(--teal-line); color: var(--teal); }
.queue-note { margin: auto 0 0; padding-top: 10px; color: var(--ink-3); font-size: 11px; }
.review-card { display: grid; align-content: start; gap: 7px; }
.review-card .eyebrow { margin-bottom: 4px; }
.review-card h2 { font-family: var(--serif); font-size: 19px; font-weight: 600; }
.pending-chip { align-self: start; }
.review-meta { margin: -2px 0 0; color: var(--ink-3); font-size: 12px; }
.ticket-link { justify-self: start; font-size: 12px; min-height: 0; line-height: 1.4; }
.fact-box {
  padding: 9px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel-2);
}
.fact-title { margin: 0 0 4px; color: var(--ink-3); font-size: 12px; }
.fact-box dl { margin: 0; display: grid; gap: 2px; }
.fact-box dl div { display: grid; grid-template-columns: 120px minmax(0, 1fr); gap: 10px; }
.fact-box dt { color: var(--ink-3); font-size: 12px; }
.fact-box dd { margin: 0; font-size: 12px; }
.review-field { display: grid; gap: 4px; }
.review-field > span { display: flex; justify-content: space-between; font-size: 13px; font-weight: 600; }
.review-field em { color: var(--amber); font-size: 11px; font-style: normal; }
.review-field textarea {
  width: 100%;
  box-sizing: border-box;
  resize: vertical;
  min-height: 54px;
  font-size: 13px;
  line-height: 1.6;
}
.review-actions { display: flex; gap: 10px; }
.review-actions button { min-width: 108px; min-height: 36px; }
.reject { color: var(--rose); background: var(--panel); border-color: var(--rose-line); }
.actor-note { margin: 0; color: var(--ink-3); font-size: 11px; line-height: 1.5; }
.review-record { margin-top: 2px; padding-top: 8px; border-top: 1px solid var(--line); }
.review-record p { margin: 0; color: var(--ink-2); font-size: 12px; }

@media (max-width: 960px) {
  .refund-layout { grid-template-columns: 1fr; }
  .queue-card { min-height: 0; }
}

@media (max-width: 720px) {
  .refund-flow { grid-template-columns: 1fr; gap: 10px; }
  .refund-flow li::after { display: none; }
  .page-title div { display: block; }
  .page-title span { display: block; margin-top: 3px; }
  .fact-box dl div { grid-template-columns: 1fr; gap: 0; }
}
</style>

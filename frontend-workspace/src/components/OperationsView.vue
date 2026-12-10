<script setup lang="ts">
/**
 * 主管运营视图（S-P1 / 票 246）。
 *
 * <p>只读聚合：四张指标卡、近 7 天退款漏斗、审计完整性与最近 20 条退款审计。
 * 这里没有任何干预动作，组件只发一个 `refresh`。拦截数是进程内日分桶，
 * 文案由 `guardBlocksCaption` 固定，不能显示成「今日全量」。
 */
import type { OperationsSummary } from '../api'
import { formatTime } from '../lib/format'
import {
  actorText,
  auditActionLabel,
  auditCompletenessText,
  funnelShare,
  guardBlocksCaption,
  latencyText,
} from '../lib/operations'

defineProps<{
  summary: OperationsSummary | null
  loading: boolean
  error: string
}>()

const emit = defineEmits<{ refresh: [] }>()
</script>

<template>
  <section class="view-panel operations-panel">
    <div class="pane-head">
      <h2>运营</h2>
      <button class="ghost" type="button" :disabled="loading" @click="emit('refresh')">
        {{ loading ? '读取中…' : '刷新数据' }}
      </button>
    </div>
    <p class="hint">
      只读运营面：退款与工单来自 biz-mock，审计来自退款审批留痕，拦截数来自本进程计数。
      这里不做任何干预动作，也不改变退款状态。
    </p>

    <p v-if="error" class="empty error-text">{{ error }}</p>
    <p v-else-if="loading && !summary" class="empty">正在读取运营数据…</p>

    <template v-if="summary && !error">
      <div class="ops-kpis">
        <article class="ops-kpi">
          <span>待审退款</span>
          <strong>{{ summary.pendingRefunds }}</strong>
          <small>不限提案时间，当前等待人工审核</small>
        </article>
        <article class="ops-kpi">
          <span>平均审批时延</span>
          <strong>{{ latencyText(summary.averageReviewSeconds) }}</strong>
          <small>提案 → 审核完成（推导值，非操作耗时）</small>
        </article>
        <article class="ops-kpi danger-kpi">
          <span>今日拦截</span>
          <strong>{{ summary.guardBlocks.today }}</strong>
          <small>{{ guardBlocksCaption(summary.guardBlocks.semantics) }}</small>
        </article>
        <article class="ops-kpi">
          <span>SLA 超时工单</span>
          <strong>{{ summary.slaOverdueTickets }}</strong>
          <small>未解决且已打超时戳或截止已过</small>
        </article>
      </div>

      <div class="ops-grid">
        <section class="ops-block">
          <h3>近 {{ summary.windowDays }} 天退款漏斗</h3>
          <ul class="distribution">
            <li>
              <span>提案</span>
              <strong>{{ summary.refundFunnel.proposed }}</strong>
            </li>
            <li>
              <span>放行 <small>{{ funnelShare(summary.refundFunnel.released, summary.refundFunnel.proposed) }}</small></span>
              <strong>{{ summary.refundFunnel.released }}</strong>
            </li>
            <li>
              <span>驳回 <small>{{ funnelShare(summary.refundFunnel.rejected, summary.refundFunnel.proposed) }}</small></span>
              <strong>{{ summary.refundFunnel.rejected }}</strong>
            </li>
            <li>
              <span>cohort 待审 <small>{{ funnelShare(summary.refundFunnel.pending, summary.refundFunnel.proposed) }}</small></span>
              <strong>{{ summary.refundFunnel.pending }}</strong>
            </li>
          </ul>
          <p class="fine">窗口 {{ formatTime(summary.windowStart) }} 起 · 生成于 {{ formatTime(summary.generatedAt) }}</p>
        </section>

        <section class="ops-block">
          <h3>审计完整性</h3>
          <p class="audit-line">{{ auditCompletenessText(summary.reviewAudit.reviewed, summary.reviewAudit.complete, summary.reviewAudit.missing) }}</p>
          <p v-if="summary.reviewAudit.missingRefundIds.length" class="empty">
            缺事件退款单：<span class="mono">{{ summary.reviewAudit.missingRefundIds.join('、') }}</span>
          </p>
          <p v-else class="fine">每条已审核退款都有且仅有一条已验签的放行/驳回事件。</p>
        </section>
      </div>

      <section class="ops-block">
        <h3>最近 {{ summary.recentRefundEvents.length }} 条退款审计</h3>
        <table v-if="summary.recentRefundEvents.length">
          <thead>
            <tr><th>时间</th><th>动作</th><th>操作者</th><th>退款单</th></tr>
          </thead>
          <tbody>
            <tr v-for="event in summary.recentRefundEvents" :key="event.eventId">
              <td>{{ formatTime(event.occurredAt) }}</td>
              <td>{{ auditActionLabel(event.action) }}</td>
              <td>{{ actorText(event.actor, event.actorAuthenticated) }}</td>
              <td class="mono">{{ event.refundId || event.objectId }}</td>
            </tr>
          </tbody>
        </table>
        <p v-else class="empty">最近没有放行或驳回留痕</p>
      </section>
    </template>

    <p v-else-if="!loading && !error" class="empty">点击“刷新数据”读取运营数据。</p>
  </section>
</template>

<style scoped>
.ops-kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 10px; }
.ops-kpi {
  background: var(--panel); border: 1px solid var(--line); border-radius: var(--radius-lg);
  padding: 14px; display: grid; gap: 4px;
}
.ops-kpi span { color: var(--ink-3); font-size: 12px; }
.ops-kpi strong { font-size: 24px; line-height: 1.15; }
.ops-kpi small { color: var(--ink-3); font-size: 12px; }
.danger-kpi strong { color: var(--rose); }
.ops-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.ops-block { background: var(--panel); border: 1px solid var(--line); border-radius: var(--radius-lg); padding: 14px; }
.ops-block h3 { margin: 0 0 10px; font-size: 13px; }
.distribution { list-style: none; margin: 0; padding: 0; display: grid; gap: 7px; }
.distribution li {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 7px 8px; background: var(--bg); border-radius: var(--radius-sm); font-size: 12px;
}
.distribution span { color: var(--ink-2); overflow-wrap: anywhere; }
.distribution small { color: var(--ink-3); margin-left: 6px; }
.distribution strong { color: var(--ink); }
.audit-line { margin: 0 0 10px; font-size: 14px; font-weight: 600; }
.error-text { color: var(--rose); }
.fine { color: var(--ink-3); font-size: 12px; margin: 10px 0 0; }

@media (max-width: 960px) {
  .ops-kpis, .ops-grid { grid-template-columns: 1fr; }
}

@media (max-width: 640px) {
  .ops-block { overflow-x: auto; }
}
</style>

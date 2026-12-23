<script setup lang="ts">
/**
 * 编排质量视图（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>只读旁路报表（ADR 0073）：这里没有任何干预动作，所以组件也只发一个 `refresh`。
 * 没有服务端回执的时间字段就不摆相对时间，避免把聚合计数伪装成逐条审计事件。
 */
import { computed } from 'vue'
import type { QualityReport } from '../api'
import { formatTime, ratioText, secondsText } from '../lib/format'

const props = defineProps<{
  quality: QualityReport | null
  qualityLoading: boolean
  blockedReasonEntries: Array<[string, number]>
  auditActionEntries: Array<[string, number]>
  handoffContextLossCount: number
}>()

const emit = defineEmits<{ refresh: [] }>()

const maxBlocked = computed(() => Math.max(1, ...props.blockedReasonEntries.map(([, count]) => count)))

function barWidth(count: number, max: number): string {
  return `${Math.max(8, Math.round((count / max) * 100))}%`
}

function riskText(value: unknown): string {
  const risk = String(value ?? '').toUpperCase()
  if (risk === 'LOW') return '低'
  if (risk === 'MEDIUM' || risk === 'MED') return '中'
  if (risk === 'HIGH') return '高'
  return String(value ?? '—')
}

function riskTone(value: unknown): string {
  const risk = String(value ?? '').toUpperCase()
  if (risk === 'LOW') return 'low'
  if (risk === 'MEDIUM' || risk === 'MED') return 'medium'
  if (risk === 'HIGH') return 'high'
  return 'unknown'
}

function yesNo(value: unknown): string {
  if (value === true || value === 'true' || value === 'YES') return '是'
  if (value === false || value === 'false' || value === 'NO') return '否'
  return String(value ?? '—')
}

const AUDIT_ACTION_LABEL: Record<string, string> = {
  'identity.login.succeeded': '坐席登录',
  TICKET_CLAIMED: '领取工单',
  TICKET_RELEASED: '释放工单',
  TICKET_RESOLVED: '工单结单',
  REFUND_APPROVED: '退款审核放行',
  REFUND_REJECTED: '退款审核驳回',
  FEEDBACK_REVIEWED: '反馈复核',
  KNOWLEDGE_REVISION_FILED: '知识附稿',
  KNOWLEDGE_REVISION_PUBLISHED: '知识发布',
  KNOWLEDGE_REVISION_EFFECTIVE: '知识生效',
}

function actionLabel(action: string): string {
  return AUDIT_ACTION_LABEL[action] ?? action
}
</script>

<template>
  <section class="view-panel quality-panel">
    <header class="page-title">
      <div>
        <h1>编排质量</h1>
        <span>只读旁路报表 · 这里不做任何干预动作</span>
      </div>
      <button class="primary refresh-btn" type="button" :disabled="qualityLoading" @click="emit('refresh')">
        {{ qualityLoading ? '读取中…' : '刷新报表' }}
      </button>
    </header>

    <p class="scope-bar">
      口径：Handoff、工具风险与摩擦模式来自本进程累计指标；坐席动作来自审计流最近 15 分钟。
    </p>

    <p v-if="qualityLoading" class="empty">正在读取编排质量报表…</p>

    <template v-else-if="quality">
      <div class="quality-kpis">
        <article class="quality-kpi">
          <span>请求 / 降级</span>
          <strong>{{ quality.requests.total }} / {{ quality.requests.fallbacks }}</strong>
          <small>降级率 {{ ratioText(quality.requests.fallbackRatio) }}</small>
        </article>
        <article class="quality-kpi">
          <span>Handoff 允许 / 拒绝</span>
          <strong>{{ quality.handoff.allowed }} / {{ quality.handoff.blocked }}</strong>
          <small>拒绝率 {{ ratioText(quality.handoff.blockedRatio) }}</small>
        </article>
        <article class="quality-kpi">
          <span>决策耗时</span>
          <strong>{{ secondsText(quality.handoff.decisionSeconds.meanSeconds) }}</strong>
          <small>最大 {{ secondsText(quality.handoff.decisionSeconds.maxSeconds) }}</small>
        </article>
        <article class="quality-kpi">
          <span>上下文丢失</span>
          <strong>{{ handoffContextLossCount }}</strong>
          <small>Handoff 后重复追问同一槽位</small>
        </article>
      </div>

      <div class="quality-grid">
        <section class="quality-block">
          <h3>Blocked 原因分布</h3>
          <ul v-if="blockedReasonEntries.length" class="distribution bars">
            <li v-for="[reason, count] in blockedReasonEntries" :key="reason">
              <span>{{ reason }}</span>
              <div class="bar-track" aria-hidden="true">
                <i :style="{ width: barWidth(count, maxBlocked) }"></i>
              </div>
              <strong>{{ count }}</strong>
            </li>
          </ul>
          <p v-else class="empty">还没有被拒绝的 Handoff</p>
        </section>

        <section class="quality-block">
          <h3>摩擦模式</h3>
          <ul class="distribution friction">
            <li>
              <span>工具成功后仍降级</span>
              <strong>{{ quality.friction.toolSuccessFallbacks }}</strong>
            </li>
            <li>
              <span>重复追问槽位</span>
              <strong>{{ quality.friction.repeatedSlotAsks }}</strong>
            </li>
            <li>
              <span>Handoff 上下文丢失</span>
              <strong>{{ handoffContextLossCount }}</strong>
            </li>
          </ul>
          <p v-if="quality.friction.repeatedSlotAsksByPhase.length" class="fine">
            已按 same / cross 分相统计，只有跨阶段重复追问才进入告警。
          </p>
        </section>

        <section class="quality-block risk-block">
          <h3>工具风险面</h3>
          <div v-if="quality.toolRisk.rows.length" class="risk-table-wrap">
            <table>
              <thead><tr><th>工具</th><th>风险</th><th>HITL</th><th>角色</th><th>次数</th></tr></thead>
              <tbody>
                <tr v-for="(row, index) in quality.toolRisk.rows" :key="index">
                  <td>{{ String(row.tool ?? '—') }}</td>
                  <td><span class="risk-chip" :class="riskTone(row.risk)">{{ riskText(row.risk) }}</span></td>
                  <td>{{ yesNo(row.hitl) }}</td>
                  <td>{{ String(row.role ?? '—') }}</td>
                  <td class="num">{{ row.count }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="empty">还没有工具尝试</p>
        </section>

        <section class="quality-block">
          <header class="block-head">
            <h3>最近坐席动作</h3>
            <span class="window-chip">审计流 {{ quality.audit.windowMinutes ?? 15 }} 分钟</span>
          </header>
          <p v-if="!quality.audit.available" class="empty">审计流暂时读不到；指标部分仍可读。</p>
          <ul v-else-if="auditActionEntries.length" class="audit-list">
            <li v-for="[action, count] in auditActionEntries" :key="action">
              <span :title="action">{{ actionLabel(action) }}</span>
              <strong>{{ count }} 次</strong>
            </li>
          </ul>
          <p v-else class="empty">最近 {{ quality.audit.windowMinutes ?? 15 }} 分钟没有坐席留痕动作</p>
        </section>
      </div>
      <p class="fine quality-foot">
        数据时间：{{ formatTime(quality.generatedAt) }} · 口径：{{ quality.scope }}
      </p>
    </template>
    <p v-else class="empty">点击“刷新报表”读取编排质量数据。</p>
  </section>
</template>

<style scoped>
.quality-panel { gap: 12px; }
.page-title { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.page-title div { display: flex; align-items: baseline; gap: 16px; }
.page-title h1 { margin: 0; font-family: var(--serif); font-size: 24px; font-weight: 600; }
.page-title span { color: var(--ink-3); font-size: 13px; }
.refresh-btn { min-width: 104px; }
.scope-bar {
  margin: 0;
  padding: 11px 16px;
  border: 1px solid var(--teal-line-2);
  border-radius: var(--radius-lg);
  background: var(--teal-wash);
  color: var(--ink-2);
  font-size: 12px;
}
.quality-kpis { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.quality-kpi {
  background: var(--panel); border: 1px solid var(--line); border-radius: var(--radius-lg);
  padding: 14px 16px; display: grid; gap: 4px;
}
.quality-kpi span { color: var(--ink-3); font-size: 12px; }
.quality-kpi strong { font-size: 22px; line-height: 1.15; font-variant-numeric: tabular-nums; }
.quality-kpi small { color: var(--ink-3); font-size: 11px; }
.quality-kpi:last-child strong { color: var(--rose); }
.quality-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; align-items: stretch; }
.quality-block {
  background: var(--panel); border: 1px solid var(--line); border-radius: var(--radius-lg);
  padding: 14px 16px;
}
.quality-block h3 { margin: 0 0 10px; font-size: 13px; font-family: var(--serif); font-weight: 700; }
.distribution { list-style: none; margin: 0; padding: 0; display: grid; gap: 7px; }
.distribution li {
  min-height: 34px; display: flex; align-items: center; gap: 12px; padding: 6px 0;
  border-bottom: 1px solid var(--line-2); font-size: 12px;
}
.distribution li:last-child { border-bottom: none; }
.distribution span { color: var(--ink-2); overflow-wrap: anywhere; }
.distribution strong { margin-left: auto; color: var(--ink); font-variant-numeric: tabular-nums; }
.bars li { display: grid; grid-template-columns: minmax(110px, 1fr) minmax(90px, .9fr) 24px; }
.bar-track { height: 8px; border-radius: var(--radius-full); background: var(--panel-2); overflow: hidden; }
.bar-track i { display: block; height: 100%; border-radius: inherit; background: var(--amber); }
.friction strong {
  padding: 1px 9px;
  border-radius: var(--radius-full);
  background: var(--amber-soft);
  color: var(--amber-ink);
}
.risk-table-wrap { overflow-x: auto; }
.risk-block table th { font-size: 11px; padding: 6px 8px; }
.risk-block table td { padding: 8px; font-size: 12px; border-bottom: 1px solid var(--line-2); }
.risk-block table tr:last-child td { border-bottom: none; }
.risk-chip {
  display: inline-flex;
  min-width: 28px;
  justify-content: center;
  padding: 2px 8px;
  border-radius: var(--radius-full);
  font-size: 11px;
}
.risk-chip.low { color: var(--teal); background: var(--teal-soft); }
.risk-chip.medium { color: var(--amber-ink); background: var(--amber-soft); }
.risk-chip.high { color: var(--rose); background: var(--rose-soft); }
.risk-chip.unknown { color: var(--ink-3); background: var(--panel-2); }
.num { text-align: right; font-variant-numeric: tabular-nums; }
.block-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.window-chip { color: var(--ink-3); font-size: 11px; border: 1px solid var(--line); border-radius: var(--radius-full); padding: 1px 8px; }
.audit-list { list-style: none; margin: 0; padding: 0; display: grid; }
.audit-list li { display: flex; justify-content: space-between; gap: 12px; padding: 9px 0; border-bottom: 1px solid var(--line-2); font-size: 12px; }
.audit-list li:last-child { border-bottom: none; }
.audit-list strong { font-weight: 500; color: var(--ink-3); }
.quality-foot { margin: 0; }

@media (max-width: 960px) {
  .quality-kpis, .quality-grid { grid-template-columns: 1fr; }
}

@media (max-width: 640px) {
  .page-title div { display: block; }
  .page-title span { display: block; margin-top: 3px; }
}
</style>

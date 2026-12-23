<script setup lang="ts">
/**
 * 对话流（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>`messages` 是**按引用**传进来的：流式回答在根组件里原地改对象
 * （`text += chunk`、`trace = [...]`），任何拷贝都会让文字停在某一帧。
 */
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import type { ChatMessage, ServerAgentRun } from '../lib/format'
import {
  agentDuration,
  agentPhases,
  agentPlanSteps,
  agentStepText,
  agentStepTone,
  groupCitations,
  renderMarkdown,
  serverPlanText,
  serverRunDuration,
  serverStateLabel,
} from '../lib/format'
import { fetchAgentRun } from '../lib/chat'

const props = defineProps<{
  messages: ChatMessage[]
  /** 当前登录令牌；服务端留档按 answerId 回读时使用。 */
  authToken: string
  asking: boolean
  /** 店铺名，会话头用它说明「正在和谁对话」。 */
  storeLabel: string
  /** 本次对话里识别到的订单号；为空时不显示关联 chip。 */
  orderNo: string
  /** 正在写原因的那一条（只有点踩会展开表单）；null 表示没有。 */
  feedbackDraft: { index: number; verdict: 'UP' | 'DOWN' } | null
  feedbackInFlight: boolean
}>()

const feedbackReason = defineModel<string>('feedbackReason', { required: true })

const emit = defineEmits<{
  retry: [index: number]
  rate: [index: number, verdict: 'UP' | 'DOWN']
  submitFeedback: []
  cancelFeedback: []
  openSession: []
  handoff: []
}>()

// ── 滚动跟随（round45 票 191）──────────────────────────────────────────────
// 原来整页没有任何滚动跟随：新回答接在下面，视口停在顶部，用户看不到自己刚问的答案。
// 跟随只在「本来就贴着底部」时发生；用户往回翻的时候不把人拽回来。
const threadEl = ref<HTMLElement | null>(null)
const stick = ref(true)
const lastTextLength = computed(() => {
  const last = props.messages[props.messages.length - 1]
  return last ? last.text.length : 0
})

function nearBottom(el: HTMLElement) {
  return el.scrollHeight - el.scrollTop - el.clientHeight <= 96
}

function onThreadScroll() {
  if (threadEl.value) stick.value = nearBottom(threadEl.value)
}

watch([() => props.messages.length, lastTextLength], async ([count], [previous]) => {
  const el = threadEl.value
  if (!el) return
  const last = props.messages[props.messages.length - 1]
  // 自己刚发的消息（以及它的占位回答）一定跟随；其余只在贴着底部时跟随。
  const justAsked = typeof previous === 'number' && count > previous
    && (last?.role === 'user' || last?.pending === true)
  if (!justAsked && !stick.value) return
  await nextTick()
  el.scrollTop = el.scrollHeight
  stick.value = true
})

onMounted(() => {
  if (threadEl.value) threadEl.value.scrollTop = threadEl.value.scrollHeight
  loadMissingServerRuns()
})

// ── 服务端留档（SP-2）────────────────────────────────────────────────────────
// 本地 trace 为空时自动回读；本地 trace 仍在时只在用户点开「服务端留档」后回读。
interface ServerRunState {
  loading?: boolean
  loaded?: boolean
  error?: string
  run?: ServerAgentRun
}

const serverRuns = reactive<Record<string, ServerRunState>>({})

function loadServerRun(answerId: string) {
  if (!answerId) return
  const current = serverRuns[answerId]
  if (current?.loading || current?.loaded) return
  if (!props.authToken) {
    serverRuns[answerId] = { loaded: true, error: '登录态已失效，暂时读不到服务端轨迹。' }
    return
  }
  serverRuns[answerId] = { loading: true }
  void fetchAgentRun(props.authToken, answerId)
    .then((result) => {
      if (result.status === 200 && result.body && typeof result.body === 'object') {
        serverRuns[answerId] = { loaded: true, run: result.body as ServerAgentRun }
        return
      }
      serverRuns[answerId] = {
        loaded: true,
        error: result.status === 404
          ? '这条回答的服务端留档已不可见（可能超过 30 天）。'
          : '服务端轨迹暂时读不到，不影响本次对话。',
      }
    })
    .catch(() => {
      serverRuns[answerId] = { loaded: true, error: '服务端轨迹暂时读不到，不影响本次对话。' }
    })
}

function loadMissingServerRuns() {
  for (const message of props.messages) {
    if (message.role === 'assistant' && message.answerId && !message.trace?.length) {
      loadServerRun(message.answerId)
    }
  }
}

watch(
  () => props.messages.map((message) => message.answerId ?? '').join('|'),
  loadMissingServerRuns,
)

function onServerToggle(answerId: string, event: Event) {
  const target = event.target as HTMLDetailsElement | null
  if (target?.open) loadServerRun(answerId)
}

function traceOf(answerId: string) {
  return serverRuns[answerId]?.run?.trace ?? []
}

function planOf(answerId: string) {
  return serverRuns[answerId]?.run?.plan ?? []
}

function citationsOf(answerId: string) {
  return serverRuns[answerId]?.run?.citations ?? []
}

function durationOf(answerId: string) {
  const run = serverRuns[answerId]?.run
  return run ? serverRunDuration(run) : ''
}
</script>

<template>
  <div class="thread-shell">
    <header class="thread-head">
      <div class="thread-id">
        <span class="live-dot" aria-hidden="true"></span>
        <div>
          <strong>在线客服</strong>
          <small>{{ storeLabel }} · 通常几分钟内回复</small>
        </div>
      </div>
      <div class="thread-context">
        <span v-if="orderNo" class="order-chip">
          关联订单 <b class="mono">{{ orderNo }}</b>
        </span>
        <button class="link session-trigger" type="button" @click="emit('openSession')">会话详情</button>
      </div>
    </header>
    <slot />

    <section
      ref="threadEl"
      class="thread"
      role="log"
      aria-live="polite"
      aria-relevant="additions text"
      aria-atomic="false"
      @scroll="onThreadScroll"
    >
      <div class="day-divider"><span>本次会话</span></div>
      <div v-for="(m, i) in messages" :key="i" class="msg" :class="m.role">
      <div class="msg-who">{{ m.role === 'user' ? '我' : '客服' }}</div>
      <div class="bubble" :class="{ streaming: m.pending }">
        <span v-if="m.pending && !m.text" class="typing">正在回答</span>
        <span
          v-else-if="m.role === 'assistant'"
          class="bubble-text md"
          v-html="renderMarkdown(m.text)"
        ></span>
        <template v-else>{{ m.text }}</template>
      </div>
      <p v-if="m.note" class="fallback">{{ m.note }}</p>
      <!-- 逐条运行轨迹默认收起：回答下方先只给结论，想看过程再点开。 -->
      <details v-if="m.trace?.length" class="agent-run">
        <summary>
          <span class="agent-dot" :class="{ running: m.pending }"></span>
          <span class="agent-title">执行步骤</span>
          <span class="agent-chain">识别意图 → 查询缓存 → 检索政策条款 → 调用工具 → 汇总结果与引用</span>
          <span class="agent-chevron">›</span>
        </summary>
        <div class="agent-body">
          <p class="agent-overview">
            {{ m.trace.length }} 步<template v-if="agentDuration(m.trace)"> · {{ agentDuration(m.trace) }}</template>
          </p>
          <ol v-if="agentPlanSteps(m.trace).length" class="agent-plan">
            <li v-for="(item, pi) in agentPlanSteps(m.trace)" :key="pi">
              <span class="plan-dot"></span><span>{{ item }}</span>
            </li>
          </ol>
          <section v-for="phase in agentPhases(m.trace)" :key="phase.key" class="agent-phase">
            <header>
              <span class="phase-title">{{ phase.title }}</span>
              <span class="phase-hint">{{ phase.hint }}</span>
            </header>
            <ol>
              <li v-for="(step, si) in phase.steps" :key="si" :class="[step.kind, agentStepTone(step)]">
                <span class="step-dot"></span>
                <span>{{ agentStepText(step) }}</span>
              </li>
            </ol>
          </section>
          <details class="agent-raw">
            <summary>查看原始步骤</summary>
            <ol>
              <li v-for="(step, si) in m.trace" :key="si" :class="step.kind">{{ agentStepText(step) }}</li>
            </ol>
          </details>
        </div>
      </details>
      <!-- 服务端留档：默认收起；本地 trace 为空时自动回读，否则点开再拉。 -->
      <details
        v-if="m.role === 'assistant' && m.answerId"
        class="agent-run server-run"
        @toggle="onServerToggle(m.answerId, $event)"
      >
        <summary>
          <span class="agent-dot"></span>
          <span class="agent-title">服务端留档</span>
          <span class="server-hint">刷新/换标签页后仍可回看</span>
          <span class="agent-chevron">›</span>
        </summary>
        <div class="agent-body">
          <p v-if="serverRuns[m.answerId]?.loading" class="agent-overview">正在读取服务端轨迹…</p>
          <p v-else-if="serverRuns[m.answerId]?.error" class="run-error">
            {{ serverRuns[m.answerId]?.error }}
          </p>
          <template v-else-if="serverRuns[m.answerId]?.run">
            <p class="agent-overview">
              {{ traceOf(m.answerId).length }} 步<template v-if="durationOf(m.answerId)">
                · {{ durationOf(m.answerId) }}</template>
              <template v-if="serverRuns[m.answerId]?.run?.degraded"> · 降级</template>
            </p>
            <ol class="server-steps">
              <li v-for="(step, si) in traceOf(m.answerId)" :key="si">
                <span class="step-dot"></span>
                <span>{{ serverStateLabel(step.state) }}</span>
                <span v-if="step.elapsedMillis" class="server-meta">+{{ step.elapsedMillis }}ms</span>
              </li>
            </ol>
            <ol v-if="planOf(m.answerId).length" class="agent-plan server-plan">
              <li v-for="(step, pi) in planOf(m.answerId)" :key="pi">
                <span class="plan-dot"></span><span>{{ serverPlanText(step) }}</span>
              </li>
            </ol>
            <div v-if="citationsOf(m.answerId).length" class="server-cites">
              <p class="agent-overview">引用 {{ citationsOf(m.answerId).length }} 条</p>
              <ul>
                <li v-for="(citation, ci) in citationsOf(m.answerId)" :key="ci">
                  <span>{{ citation.heading || citation.ruleId || '（未标注）' }}</span>
                  <span v-if="citation.doc" class="server-meta">{{ citation.doc }}</span>
                </li>
              </ul>
            </div>
          </template>
          <p v-else class="agent-overview">展开后读取这条回答的服务端轨迹。</p>
        </div>
      </details>
      <div v-if="m.stopped || m.failed" class="msg-actions">
        <button class="link" type="button" :disabled="asking" @click="emit('retry', i)">重试</button>
        <span class="fine">问题已经留在上面，不用重新输入。</span>
      </div>
      <details v-if="m.citations?.length" class="cites">
        <summary>
          <span class="cites-title">依据 {{ m.citations.length }} 条知识</span>
          <span class="cites-meta">{{ groupCitations(m.citations).length }} 份文档 · 展开</span>
        </summary>
        <div class="cite-body">
          <section v-for="group in groupCitations(m.citations)" :key="group.doc || '未标注'" class="cite-group">
            <h4>{{ group.doc || '未标注文档' }}</h4>
            <ul>
              <li v-for="(c, j) in group.items" :key="c.ruleId || j">
                <span class="cite-h">{{ c.heading || '（未标注小节）' }}</span>
                <span v-if="c.ruleId" class="cite-rule mono">{{ c.ruleId }}</span>
              </li>
            </ul>
          </section>
          <p class="cite-foot">只列本次回答引用到的条款，不代表整份文档都已生效。</p>
        </div>
      </details>
      <div v-if="m.citations?.length" class="cite-chips" aria-label="引用条款">
        <span v-for="(c, j) in m.citations.slice(0, 4)" :key="j" class="cite-chip">
          引用 · {{ c.heading || c.ruleId || '未标注条款' }}
        </span>
      </div>
      <!--
        显式反馈（round45 票 191）：入口一直在后端（ADR 0039），页面却只有「重试」。
        点踩会进人工复核队列，是知识飞轮的真实起点；点赞只计数、不审。
      -->
      <div
        v-if="m.role === 'assistant' && !m.pending && !m.failed && !m.stopped"
        class="rate"
      >
        <span v-if="m.feedbackState === 'sending'" class="rate-done">正在提交…</span>
        <span v-else-if="m.feedback" class="rate-done">
          {{ m.feedback === 'UP' ? '已记下：这条回答有用' : '已记下：会进入人工复核' }}
        </span>
        <template v-else>
          <span class="rate-ask">这条回答有用吗？</span>
          <button class="rate-btn" type="button" :disabled="feedbackInFlight" @click="emit('rate', i, 'UP')">有用</button>
          <button class="rate-btn" type="button" :disabled="feedbackInFlight" @click="emit('rate', i, 'DOWN')">没用</button>
        </template>
        <button class="rate-btn handoff-btn" type="button" :disabled="asking" @click="emit('handoff')">转人工</button>
      </div>
      <form
        v-if="feedbackDraft?.index === i && feedbackDraft.verdict === 'DOWN'"
        class="rate-reason"
        @submit.prevent="emit('submitFeedback')"
      >
        <input
          v-model="feedbackReason"
          type="text"
          maxlength="200"
          placeholder="哪里不对？（可选，会一起进复核队列）"
          aria-label="反馈原因"
        />
        <button class="rate-submit" type="submit" :disabled="feedbackInFlight">
          {{ feedbackInFlight ? '提交中…' : '提交' }}
        </button>
        <button class="link" type="button" :disabled="feedbackInFlight" @click="emit('cancelFeedback')">取消</button>
      </form>
      <p v-if="m.feedbackError" class="rate-error">{{ m.feedbackError }}</p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.thread-shell { display: flex; flex-direction: column; flex: 1; min-height: 0; }
.thread-head {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 10px 22px 6px; flex: none; background: transparent;
}
.thread-id { display: flex; align-items: center; gap: 9px; min-width: 0; }
.thread-id > div { display: flex; align-items: baseline; gap: 7px; }
.live-dot {
  width: 7px; height: 7px; border-radius: 50%; background: var(--green); flex: none;
  box-shadow: 0 0 0 3px var(--green-soft, #ecfdf3);
}
.thread-id strong { display: block; font-size: 12px; line-height: 1.3; font-weight: 500; color: var(--ink-2); }
.thread-id small { display: block; color: var(--ink-3); font-size: 11px; }
.thread-id small::before { content: '·'; margin-right: 6px; }
.thread-context { display: flex; align-items: center; gap: 8px; min-width: 0; }
.order-chip {
  display: inline-flex; align-items: center; gap: 5px;
  font-size: 12px; color: var(--teal-ink);
  background: var(--teal-soft); border: 1px solid var(--teal-line);
  border-radius: var(--radius-sm); padding: 2px 9px; white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.order-chip b { font-weight: 600; }
.session-trigger {
  flex: none; font-size: 12px; color: var(--teal); white-space: nowrap;
}
.session-trigger:hover { text-decoration: underline; }
.day-divider {
  display: none;
}
.day-divider::before, .day-divider::after {
  content: ''; height: 1px; background: var(--line-2); flex: 1;
}
.thread { display: flex; flex-direction: column; gap: 11px; padding: 12px 22px 16px; flex: 1; min-height: 0; overflow-y: auto; }
.msg { display: flex; flex-direction: column; align-items: flex-start; max-width: 100%; }
.msg.user { align-self: flex-end; align-items: flex-end; text-align: right; max-width: 72%; }
.msg.assistant { align-self: stretch; width: 100%; }
.msg-who { display: none; }
.bubble {
  order: 1;
  border: 1px solid var(--line); border-radius: 10px; padding: 11px 15px;
  white-space: pre-wrap; overflow-wrap: anywhere; background: var(--panel); text-align: left;
  font-size: 13px; line-height: 1.65;
}
.msg.assistant .bubble { box-sizing: border-box; width: 100%; }
.msg.user .bubble { background: var(--teal); border-color: var(--teal); color: #fff; }
.bubble.streaming::after { content: '▍'; color: var(--teal); margin-left: 2px; animation: blink 1s steps(2, start) infinite; }
.msg.user .bubble.streaming::after { color: #fff; }
@keyframes blink { 50% { opacity: 0; } }
.md p { margin: 0 0 8px; }
.md p:last-child { margin-bottom: 0; }
.md ul, .md ol { margin: 2px 0 8px; padding-left: 20px; }
.md ul:last-child, .md ol:last-child { margin-bottom: 0; }
.md li { margin: 2px 0; }
.md strong { color: var(--ink); font-weight: 650; }
.md code {
  font-family: var(--mono); font-size: .92em;
  background: var(--bg); border: 1px solid var(--line-2);
  border-radius: 4px; padding: 0 4px;
}
.typing { color: var(--ink-3); }
.typing::after { content: '…'; }
.agent-run {
  order: 0;
  width: 100%; box-sizing: border-box;
  margin: 0 0 6px; text-align: left; border: none;
  border-radius: 0; background: transparent; font-size: 11px; overflow: visible;
}
.agent-run summary {
  cursor: pointer; color: var(--ink-3); display: flex; align-items: center; gap: 7px;
  user-select: none; list-style: none; padding: 3px 0;
}
.agent-run summary::-webkit-details-marker { display: none; }
.agent-run[open] summary { border-bottom: none; }
.agent-chain {
  flex: 1; min-width: 0;
  color: var(--ink-3); font-size: 10px; letter-spacing: .01em;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.agent-dot {
  width: 8px; height: 8px; border-radius: 50%; background: var(--teal);
  box-shadow: 0 0 0 3px var(--teal-soft); flex: none;
}
.agent-dot.running { animation: pulse 1.2s ease-in-out infinite; }
@keyframes pulse { 50% { box-shadow: 0 0 0 6px rgba(15, 118, 110, .12); } }
.agent-title { color: var(--ink-2); font-weight: 500; }
.agent-overview { margin: 0; color: var(--ink-3); font-size: 12px; }
.agent-chevron { margin-left: auto; color: var(--ink-3); transition: transform .15s ease; }
.agent-run[open] .agent-chevron { transform: rotate(90deg); }
.agent-body {
  margin-top: 5px; padding: 10px 12px 12px; display: grid; gap: 12px;
  border: 1px solid var(--line); border-radius: var(--radius-md); background: var(--panel-2);
}
.agent-plan {
  list-style: none; margin: 0; padding: 8px 10px; display: grid; gap: 5px;
  background: var(--teal-wash); border: 1px solid var(--teal-line-2); border-radius: var(--radius-sm);
}
.agent-plan li { display: flex; align-items: flex-start; gap: 7px; color: var(--ink-2); line-height: 1.45; }
.plan-dot {
  width: 5px; height: 5px; border-radius: 50%; background: var(--teal); flex: none; margin-top: 6px;
}
.agent-phase header { display: flex; align-items: baseline; gap: 8px; margin: 0 0 5px; }
.phase-title { color: var(--ink); font-weight: 600; font-size: 12px; }
.phase-hint { color: var(--ink-3); font-size: 12px; }
.agent-phase ol { list-style: none; margin: 0; padding: 0 0 0 3px; display: grid; gap: 4px; }
.agent-phase li { display: flex; align-items: flex-start; gap: 8px; color: var(--ink-2); line-height: 1.45; }
.step-dot {
  width: 5px; height: 5px; border-radius: 50%; background: var(--teal-line); flex: none; margin-top: 6px;
}
.agent-phase li.ok .step-dot { background: var(--green); }
.agent-phase li.warn .step-dot { background: var(--amber); }
.agent-phase li.danger .step-dot { background: var(--rose); }
.agent-raw { border-top: 1px dashed var(--line); padding-top: 8px; }
.agent-raw summary { cursor: pointer; color: var(--ink-3); font-size: 12px; padding: 0; border: none; }
.agent-raw ol { list-style: none; margin: 6px 0 0; padding: 0 0 0 12px; display: grid; gap: 4px; border-left: 1px dashed var(--teal-line-2); }
.agent-raw li { position: relative; color: var(--ink-3); line-height: 1.45; }
.agent-raw li::before {
  content: ''; position: absolute; left: -16px; top: 6px; width: 4px; height: 4px;
  border-radius: 50%; background: var(--teal-line);
}
.server-run { order: 4 !important; margin: 3px 0 0; }
.server-run summary { padding: 4px 0; }
.server-run .agent-body { margin-top: 4px; }
.server-hint { color: var(--ink-3); font-size: 12px; }
.server-steps { list-style: none; margin: 0; padding: 0 0 0 3px; display: grid; gap: 4px; }
.server-steps li { display: flex; align-items: flex-start; gap: 8px; color: var(--ink-2); line-height: 1.45; }
.server-meta { color: var(--ink-3); font-size: 12px; margin-left: 4px; }
.run-error { margin: 0; color: var(--amber-ink); font-size: 12px; }
.server-cites ul { list-style: none; margin: 4px 0 0; padding: 0; display: grid; gap: 4px; }
.server-cites li { display: flex; align-items: baseline; gap: 8px; color: var(--ink-2); line-height: 1.45; }
.msg-actions { order: 3; display: flex; align-items: center; gap: 10px; margin-top: 6px; text-align: left; }
.msg-actions .fine { margin: 0; }
.fallback {
  order: 2;
  color: var(--amber-ink); background: var(--amber-soft); border: 1px solid var(--amber-line);
  border-radius: var(--radius-md); padding: 8px 10px; font-size: 13px; margin: 8px 0 0;
  text-align: left;
}
.cites {
  order: 5;
  margin: 8px 0 0; text-align: left; font-size: 13px;
  border: none; background: transparent; overflow: visible;
}
.cites summary {
  cursor: pointer; list-style: none; padding: 3px 0;
  display: flex; align-items: baseline; gap: 8px; color: var(--ink-2);
}
.cites summary::-webkit-details-marker { display: none; }
.cites-title { font-weight: 600; color: var(--ink); }
.cites-meta { color: var(--ink-3); font-size: 12px; margin-left: auto; }
.cites[open] summary { border-bottom: 1px solid var(--line-2); }
.cite-body {
  margin-top: 5px; padding: 10px 12px; display: grid; gap: 10px;
  border: 1px solid var(--line); border-radius: var(--radius-md); background: var(--panel-2);
}
.cite-group h4 {
  margin: 0 0 4px; font-size: 12px; font-weight: 600; color: var(--ink-3);
  font-family: var(--mono); overflow-wrap: anywhere;
}
.cite-group ul { margin: 0; padding-left: 16px; display: grid; gap: 3px; }
.cite-group li { color: var(--ink-2); }
.cite-rule { color: var(--ink-3); margin-left: 6px; font-size: 12px; }
.cite-foot { margin: 0; color: var(--ink-3); font-size: 12px; }
.cite-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.cite-chip {
  padding: 3px 9px; border-radius: var(--radius-full);
  background: var(--teal-soft); color: var(--teal-ink); font-size: 11px; line-height: 1.5;
}
.rate {
  order: 6;
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  margin-top: 2px; text-align: left; font-size: 11px;
}
.rate-ask { color: var(--ink-3); }
.rate-btn {
  border: 1px solid var(--line); background: var(--panel); color: var(--ink-2);
  border-radius: 6px; padding: 4px 13px; min-height: 28px; font: inherit; font-size: 11px;
  cursor: pointer;
}
.rate-btn:hover:not(:disabled) {
  border-color: var(--teal-line-2); color: var(--teal); background: var(--teal-wash);
}
.rate-btn:disabled { cursor: default; opacity: .6; }
.rate-done { color: var(--ink-3); }
.rate-reason { order: 7; display: flex; align-items: center; gap: 8px; margin-top: 8px; text-align: left; }
.rate-reason input {
  flex: 1; min-width: 0; border: 1px solid var(--line); border-radius: var(--radius-md);
  padding: 6px 10px; font: inherit; font-size: 13px; background: var(--panel); color: var(--ink);
}
.rate-reason input:focus-visible {
  outline: none; box-shadow: var(--ring); border-color: var(--teal-line-2);
}
.rate-submit {
  border: 1px solid var(--teal); background: var(--teal); color: #fff;
  border-radius: var(--radius-md); padding: 6px 12px; font: inherit; font-size: 13px; cursor: pointer;
}
.rate-submit:disabled { opacity: .6; cursor: default; }
.rate-error { order: 8; margin: 6px 0 0; color: var(--rose); font-size: 12px; text-align: left; }

@media (max-width: 960px) {
  .thread { max-height: 62vh; }
}

@media (max-width: 640px) {
  .thread-head { padding: 10px 14px; }
  .session-trigger { min-height: 40px; display: inline-flex; align-items: center; padding: 0 6px; }
  .order-chip { max-width: 190px; overflow: hidden; text-overflow: ellipsis; }
  .thread { padding: 16px 14px 6px; }
  .msg { max-width: 100%; }
  .msg.user { max-width: 90%; }
  .agent-chain { display: none; }
}
</style>

<script setup lang="ts">
/**
 * 知识飞轮（round44 票 190 / ADR 0078）。
 *
 * <p>这条视图是 round43 反向沉淀链的可视化面：点踩 → 复核 → 附稿 → 发布 → 生效。
 * 发布、驳回与重试仍完全由根组件发请求；这一层只画状态、保留定位与表单入口。
 *
 * <p>三条口径写死在画面上：
 * 1. 发布即生效（B14-SP / ADR 0092），写失败可重试；
 * 2. 稿件由人写，系统不生成、不润色正文（ADR 0039）；
 * 3. 「当前账号」只认本会话里的成功发布动作，历史发布只显示时间。
 */
import { computed, nextTick, ref, watch } from 'vue'
import { FEEDBACK_VERDICT_LABEL, labelOf } from 'frontend-shared'
import type { FeedbackItem, KnowledgeRevision, RevisionDraft } from '../api'
import { formatTime } from '../lib/format'
import {
  DOMAINS,
  INTENT_LABEL,
  POLICY_INTENTS,
  REVISION_STATUS_LABEL,
  SCOPES,
} from '../lib/ui'

const draft = defineModel<RevisionDraft>('draft', { required: true })

const props = defineProps<{
  tenantId?: string
  feedback: FeedbackItem[]
  feedbackLoading: boolean
  feedbackError: string
  /** 已复核且还没附过稿的反馈（round46 票 194）。 */
  reviewed: FeedbackItem[]
  /** 服务端 REVIEWED 总数（round47 票 197）。 */
  reviewedTotal: number
  /** 正在附稿的那条反馈 id；空串表示表单收起。 */
  draftFeedbackId: string
  revisions: KnowledgeRevision[]
  revisionsLoading: boolean
  revisionsError: string
  /** 本会话里由当前账号发布成功的修订 id（B7-A）。 */
  publishedIds: readonly string[]
  /** 与根上的动作锁同一个 ref：`kb:<动作>:<id>`。 */
  inFlight: string
  /** 从工单「去复核这条反馈」跳转时要定位的反馈 id（B13）。 */
  locateFeedbackId?: string
  /** 同一反馈被再次点击时递增，用来重新触发定位（B13）。 */
  locateSeq?: number
}>()

const emit = defineEmits<{
  refresh: []
  review: [feedbackId: string]
  pickFeedback: [feedbackId: string]
  cancelDraft: []
  file: []
  publish: [revisionId: string]
  reject: [revisionId: string]
  retry: [revisionId: string]
}>()

const FLOW_STEPS = [
  { key: 'down', label: '点踩', hint: '买家标没用' },
  { key: 'review', label: '复核', hint: '坐席确认问题' },
  { key: 'draft', label: '附稿', hint: '补政策口径' },
  { key: 'publish', label: '发布', hint: '署名取登录账号' },
  { key: 'effective', label: '生效', hint: '后续回答引用' },
]

const drafts = computed(() => props.revisions.filter((revision) => revision.status === 'DRAFT'))
const effective = computed(
  () => props.revisions.filter((revision) => revision.status === 'PUBLISHED' && revision.publishState === 'EFFECTIVE'),
)
const selectedFeedbackId = ref('')
const activeFeedback = computed(() => {
  const selected = [...props.feedback, ...props.reviewed].find((item) => item.id === selectedFeedbackId.value)
  return selected ?? props.feedback[0] ?? props.reviewed[0] ?? null
})

function selectFeedback(id: string) {
  selectedFeedbackId.value = id
}

/** 提交前只拦「必填没填」，不替后端判合法（400 的原文照显）。 */
const missing = computed(() => {
  if (!props.draftFeedbackId) return ''
  if (!draft.value.title.trim()) return '标题必填'
  if (!draft.value.body.trim()) return '正文必填：这一稿会原样进入语料，系统不改写'
  return ''
})

const canFile = computed(() => Boolean(props.draftFeedbackId) && !missing.value && !props.inFlight)

function reviewing(id: string): boolean {
  return props.inFlight === `kb:review:${id}`
}

function filing(): boolean {
  return props.inFlight === 'kb:file'
}

function toggling(id: string, verb: 'publish' | 'reject'): boolean {
  return props.inFlight === `kb:${verb}:${id}`
}

function statusOf(revision: KnowledgeRevision): string {
  return REVISION_STATUS_LABEL[revision.status] ?? revision.status
}

function publishStateOf(revision: KnowledgeRevision): string {
  switch (revision.publishState) {
    case 'PENDING':
      return '发布中…'
    case 'EFFECTIVE':
      return `已生效（纪元 ${revision.publishTargetEpoch ?? '—'}）`
    case 'FAILED':
      return '失败，可重试'
    default:
      return '已发布'
  }
}

function stateTone(revision: KnowledgeRevision): string {
  return (revision.publishState ?? 'legacy').toLowerCase()
}

function canRetry(revision: KnowledgeRevision): boolean {
  return revision.status === 'PUBLISHED' && revision.publishState === 'FAILED'
}

function retrying(id: string): boolean {
  return props.inFlight === `kb:retry:${id}`
}

function signedByCurrent(revision: KnowledgeRevision): boolean {
  return props.publishedIds.includes(revision.id)
}

function intentOf(value: string): string {
  return INTENT_LABEL[value] ?? value
}

function scopeOf(value: string): string {
  return value === 'PLATFORM' ? '平台通用' : '本店专用'
}

async function locateFeedbackRow() {
  const id = props.locateFeedbackId
  if (!id || typeof document === 'undefined') return
  await nextTick()
  if (typeof document === 'undefined') return
  const row = document.getElementById(`feedback-row-${id}`)
  row?.scrollIntoView({ block: 'center', behavior: 'smooth' })
}

watch(
  [() => props.locateFeedbackId, () => props.locateSeq, () => props.feedback.length],
  () => {
    void locateFeedbackRow()
  },
)

watch(
  [() => props.feedback, () => props.reviewed, () => props.locateFeedbackId],
  () => {
    const all = [...props.feedback, ...props.reviewed]
    const exists = all.some((item) => item.id === selectedFeedbackId.value)
    if (props.locateFeedbackId && all.some((item) => item.id === props.locateFeedbackId)) {
      selectedFeedbackId.value = props.locateFeedbackId
    } else if (!exists) {
      selectedFeedbackId.value = props.feedback[0]?.id || props.reviewed[0]?.id || ''
    }
  },
  { immediate: true },
)
</script>

<template>
  <section class="kb">
    <header class="page-title">
      <div>
        <h1>知识飞轮</h1>
        <span>买家点踩的回答，进复核、附稿、发布后生效</span>
      </div>
      <span class="count review-count">待复核 {{ feedback.length }}</span>
    </header>

    <ol class="kb-flow" aria-label="知识飞轮五个环节">
      <li v-for="(step, index) in FLOW_STEPS" :key="step.key" class="flow-step" :class="step.key">
        <span class="flow-no">{{ index + 1 }}</span>
        <span>
          <strong>{{ step.label }}</strong>
          <small>{{ step.hint }}</small>
        </span>
      </li>
    </ol>

    <div class="kb-layout">
      <div class="kb-left">
        <section class="panel review-panel">
          <header class="panel-head">
            <h3>待复核 <span class="count">{{ feedback.length }}</span></h3>
          </header>
          <p v-if="feedbackLoading" class="empty">正在读取复核队列…</p>
          <p v-else-if="feedbackError" class="empty">暂时无法读取复核队列，请刷新重试。</p>
          <p v-else-if="!feedback.length" class="empty">
            队列是空的：买家点踩且当次答案判为不达标，才会进来。
          </p>
          <ul v-else class="rows">
            <li
              v-for="item in feedback"
              :key="item.id"
              :id="'feedback-row-' + item.id"
              :data-feedback-id="item.id"
              class="row review-row"
              :class="{
                'locate-target': item.id === locateFeedbackId,
                active: activeFeedback?.id === item.id,
              }"
              @click="selectFeedback(item.id)"
            >
              <div class="row-top">
                <strong>{{ item.reason || '买家没有写明原因' }}</strong>
                <span class="pill warn">{{ labelOf(FEEDBACK_VERDICT_LABEL, item.verdict) }}</span>
              </div>
              <p class="row-sub">点踩 · 来自买家反馈 · 店铺 {{ tenantId || '当前店铺' }} · {{ item.reviewStatus }}</p>
              <time>{{ formatTime(item.createdAt) }}</time>
              <dl v-if="item.ruleIds || item.signals || item.ticketId" class="kv">
                <template v-if="item.ruleIds"><dt>命中条款</dt><dd class="mono">{{ item.ruleIds }}</dd></template>
                <template v-if="item.signals"><dt>信号</dt><dd class="mono">{{ item.signals }}</dd></template>
                <template v-if="item.ticketId"><dt>关联工单</dt><dd class="mono">{{ item.ticketId }}</dd></template>
              </dl>
              <button class="btn ghost" type="button" :disabled="!!inFlight" @click="emit('review', item.id)">
                {{ reviewing(item.id) ? '复核中…' : '标为已复核' }}
              </button>
            </li>
          </ul>
        </section>

        <section class="panel reviewed-panel">
          <header class="panel-head">
            <h3>已复核 · 可附稿 <span class="count">{{ reviewedTotal }}</span></h3>
            <span class="fine">稿件由人写</span>
          </header>
          <p v-if="!reviewed.length" class="empty">
            还没有已复核待附稿的反馈。上面复核一条，它就会落到这里。
          </p>
          <ul v-else class="rows">
            <li
              v-for="item in reviewed"
              :key="item.id"
              :id="'feedback-row-' + item.id"
              :data-feedback-id="item.id"
              class="row"
              :class="{ active: activeFeedback?.id === item.id }"
              @click="selectFeedback(item.id)"
            >
              <div class="row-top">
                <strong>{{ item.reason || '（买家没有写明原因）' }}</strong>
                <span class="pill ok">已复核</span>
              </div>
              <p class="row-sub">店铺 {{ tenantId || '当前店铺' }} · <span class="mono">{{ item.id }}</span> · {{ formatTime(item.createdAt) }}</p>
              <button
                v-if="draftFeedbackId !== item.id"
                class="btn ghost"
                type="button"
                :disabled="!!inFlight"
                @click="emit('pickFeedback', item.id)"
              >
                给这条附稿
              </button>
              <span v-else class="tag-active">正在附稿</span>
            </li>
          </ul>
        </section>

        <section class="panel effective-panel">
          <header class="panel-head">
            <h3>最近生效</h3>
            <span class="count">{{ effective.length }}</span>
          </header>
          <ul v-if="effective.length" class="effective-list">
            <li v-for="revision in effective" :key="revision.id">
              <strong>{{ revision.title }}</strong>
              <p>已发布生效，后续同类回答引用新口径。</p>
              <span class="pill ok">已生效</span>
            </li>
          </ul>
          <p v-else class="empty">还没有已生效的新口径。</p>
        </section>
      </div>

      <div class="kb-right">
        <section v-if="activeFeedback" class="panel focus-panel">
          <header class="panel-head">
            <div>
              <p class="eyebrow">知识复核</p>
              <h2>{{ activeFeedback.reason || '买家点踩的回答' }}</h2>
            </div>
            <span class="pill" :class="activeFeedback.reviewStatus === 'REVIEWED' ? 'ok' : 'warn'">
              {{ activeFeedback.reviewStatus === 'REVIEWED' ? '已复核' : '待复核' }}
            </span>
          </header>
          <p class="focus-meta">买家点踩 · {{ activeFeedback.id }} · 来自买家反馈</p>
          <section class="answer-box">
            <p class="fact-title">点踩原因（买家原话）</p>
            <p>{{ activeFeedback.reason || '买家没有写明原因。' }}</p>
            <p v-if="activeFeedback.signals || activeFeedback.ruleIds" class="gap-line">
              缺口线索：{{ activeFeedback.reason }} {{ activeFeedback.signals }} {{ activeFeedback.ruleIds }}
            </p>
          </section>
          <section class="close-loop">
            <h3>闭环记录</h3>
            <p><strong>点踩</strong><span>买家标没用，进入待复核</span></p>
            <p><strong>复核</strong><span>{{ activeFeedback.reviewStatus === 'REVIEWED' ? '坐席已确认缺口' : '等待坐席确认问题' }}</span></p>
            <p><strong>附稿</strong><span>{{ draftFeedbackId ? '正在补充政策口径' : '待人工附稿' }}</span></p>
          </section>
        </section>

        <section v-if="draftFeedbackId" class="panel draft-panel">
          <header class="panel-head">
            <h3>附稿 <span class="mono count">{{ draftFeedbackId }}</span></h3>
            <button class="link" type="button" :disabled="!!inFlight" @click="emit('cancelDraft')">收起</button>
          </header>
          <form class="draft-form" @submit.prevent="emit('file')">
            <label>
              标题
              <input v-model="draft.title" type="text" placeholder="例如：七天无理由退货的适用范围" />
            </label>
            <label>
              正文（发布后生效的新口径）
              <textarea v-model="draft.body" rows="5" placeholder="写清适用条件、时限与例外。这一段会成为检索语料。"></textarea>
            </label>
            <div class="draft-grid">
              <label>
                政策意图
                <select v-model="draft.intent">
                  <option v-for="intent in POLICY_INTENTS" :key="intent" :value="intent">{{ intentOf(intent) }}</option>
                </select>
              </label>
              <label>
                行业域
                <select v-model="draft.domain">
                  <option v-for="domain in DOMAINS" :key="domain" :value="domain">{{ domain }}</option>
                </select>
              </label>
              <label>
                作用范围
                <select v-model="draft.scope">
                  <option v-for="scope in SCOPES" :key="scope" :value="scope">{{ scopeOf(scope) }}</option>
                </select>
              </label>
            </div>
            <p v-if="missing" class="err">{{ missing }}</p>
            <div class="draft-actions">
              <button class="btn primary" type="submit" :disabled="!canFile">
                {{ filing() ? '提交中…' : '提交草稿' }}
              </button>
              <span class="fine">系统不生成、不润色正文，提交后由人决定发布。</span>
            </div>
          </form>
        </section>

        <section class="panel revision-panel">
          <header class="panel-head">
            <h3>修订与发布 <span class="count">{{ revisions.length }}</span></h3>
            <span class="fine">草稿 {{ drafts.length }} · 已生效 {{ effective.length }}</span>
          </header>
          <p v-if="revisionsLoading" class="empty">正在读取修订…</p>
          <p v-else-if="revisionsError" class="empty">暂时无法读取修订，请刷新重试。</p>
          <p v-else-if="!revisions.length" class="empty">本店还没有修订稿。</p>
          <ul v-else class="revision-list">
            <li v-for="revision in revisions" :key="revision.id" class="revision-card" :class="revision.status.toLowerCase()">
              <p class="rev-eyebrow">{{ statusOf(revision) }}</p>
              <header class="rev-head">
                <strong>{{ revision.title }}</strong>
                <span class="pill" :class="revision.status.toLowerCase()">{{ statusOf(revision) }}</span>
              </header>
              <p class="rev-meta">
                <span class="mono">{{ revision.id }}</span>
                <span>来源反馈 <span class="mono">{{ revision.feedbackId }}</span></span>
                <span>{{ intentOf(revision.intent) }}</span>
                <span>{{ revision.domain }}</span>
                <span>{{ scopeOf(revision.scope) }}</span>
              </p>
              <section class="rev-body-preview">
                <p>{{ revision.body }}</p>
              </section>
              <details class="rev-body">
                <summary>查看完整正文与元数据</summary>
                <pre>{{ revision.body }}</pre>
              </details>
              <ol class="rev-path">
                <li class="done">
                  <span class="dot"></span>附稿
                  <time>{{ formatTime(revision.createdAt) }}</time>
                </li>
                <li v-if="revision.publishedAt" class="done">
                  <span class="dot"></span>发布
                  <time>{{ formatTime(revision.publishedAt) }}</time>
                  <span v-if="signedByCurrent(revision)" class="who">当前账号</span>
                </li>
                <li v-else-if="revision.rejectedAt" class="stopped">
                  <span class="dot"></span>驳回
                  <time>{{ formatTime(revision.rejectedAt) }}</time>
                </li>
                <li v-else class="waiting">
                  <span class="dot"></span>待发布
                </li>
              </ol>
              <div v-if="revision.status === 'DRAFT'" class="rev-actions">
                <button class="btn primary" type="button" :disabled="!!inFlight" @click="emit('publish', revision.id)">
                  {{ toggling(revision.id, 'publish') ? '发布中…' : '发布并生效' }}
                </button>
                <button class="btn ghost" type="button" :disabled="!!inFlight" @click="emit('reject', revision.id)">
                  {{ toggling(revision.id, 'reject') ? '驳回中…' : '退回重写' }}
                </button>
              </div>
              <p
                v-if="revision.status === 'PUBLISHED'"
                class="publish-state"
                :class="stateTone(revision)"
                :data-publish-state="revision.publishState ?? 'LEGACY'"
              >
                <strong>{{ publishStateOf(revision) }}</strong>
                <span v-if="revision.publishState === 'FAILED'" class="fine">
                  {{ revision.publishError || '两路写入未完成，纪元未推进' }}
                </span>
              </p>
              <div v-if="canRetry(revision)" class="rev-actions">
                <button class="btn primary" type="button" :disabled="!!inFlight" @click="emit('retry', revision.id)">
                  {{ retrying(revision.id) ? '重试中…' : '重试发布' }}
                </button>
              </div>
            </li>
          </ul>
        </section>
      </div>
    </div>
  </section>
</template>

<style scoped>
.kb { display: grid; gap: 12px; }
.page-title { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.page-title div { display: flex; align-items: baseline; gap: 16px; }
.page-title h1 { margin: 0; font-family: var(--serif); font-size: 24px; font-weight: 600; }
.page-title > div > span { color: var(--ink-3); font-size: 13px; }
.review-count { color: var(--amber-ink); background: var(--amber-soft); border-color: var(--amber-line); }
.kb-flow {
  list-style: none; margin: 0; padding: 13px 20px;
  display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 18px;
  background: var(--panel); border: 1px solid var(--line); border-radius: var(--radius-panel);
}
.flow-step { position: relative; display: flex; align-items: center; gap: 10px; }
.flow-step:not(:last-child)::after {
  content: '→'; position: absolute; right: -16px; color: var(--ink-3); font-size: 12px;
}
.flow-no {
  width: 24px; height: 24px; flex: none; border-radius: 50%; display: grid; place-items: center;
  background: var(--bg); border: 1px solid var(--line); color: var(--ink-3);
  font-size: 11px; font-weight: 700;
}
.flow-step:nth-child(-n+3) .flow-no { color: #fff; background: var(--teal); border-color: var(--teal); }
.flow-step strong { display: block; font-size: 13px; }
.flow-step small { display: block; margin-top: 1px; color: var(--ink-3); font-size: 11px; }
.kb-layout { display: grid; grid-template-columns: minmax(330px, 396px) minmax(0, 1fr); gap: 14px; align-items: start; }
.kb-left, .kb-right { display: grid; gap: 12px; min-width: 0; }
.panel {
  background: var(--panel); border: 1px solid var(--line);
  border-radius: var(--radius-panel); padding: 16px 18px;
}
.panel-head { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; flex-wrap: wrap; margin-bottom: 10px; }
.panel-head h3 { margin: 0; font-size: 14px; }
.panel-head .count, .panel-head > .count {
  padding: 1px 7px; border-radius: var(--radius-full); background: var(--teal-soft);
  border: 1px solid var(--teal-line); color: var(--teal); font-size: 11px;
}
.rows { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.row { border: 1px solid transparent; border-left: 3px solid transparent; border-radius: var(--radius-md); padding: 10px 10px 11px; display: grid; gap: 6px; justify-items: start; }
.review-row { border-bottom: 1px solid var(--line-2); cursor: pointer; }
.row:hover { background: var(--panel-2); }
.review-row.locate-target, .row.active { border-left-color: var(--teal); background: var(--teal-wash); }
.row-top { display: flex; align-items: center; justify-content: space-between; gap: 10px; width: 100%; }
.row-top strong { font-size: 13px; line-height: 1.45; }
.row-sub { margin: 0; color: var(--ink-3); font-size: 11px; line-height: 1.4; }
.row time { color: var(--ink-3); font-size: 11px; }
.kv { margin: 0; display: grid; grid-template-columns: auto 1fr; gap: 2px 10px; font-size: 11px; }
.kv dt { color: var(--ink-3); }
.kv dd { margin: 0; color: var(--ink-2); overflow-wrap: anywhere; }
.pill { flex: none; font-size: 11px; border-radius: var(--radius-full); padding: 1px 8px; }
.pill.warn { color: var(--amber-ink); background: var(--amber-soft); border: 1px solid var(--amber-line); }
.pill.ok { color: var(--teal); background: var(--teal-soft); border: 1px solid var(--teal-line); }
.pill.draft { color: var(--amber-ink); background: var(--amber-soft); border: 1px solid var(--amber-line); }
.pill.published { color: var(--teal); background: var(--teal-soft); border: 1px solid var(--teal-line); }
.pill.rejected { color: var(--rose); background: var(--rose-soft); border: 1px solid var(--rose-line); }
.btn { padding: 6px 11px; font-size: 12px; }
.tag-active { color: var(--teal); font-size: 12px; }
.effective-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 10px; }
.effective-list li { padding-top: 10px; border-top: 1px solid var(--line-2); display: grid; gap: 4px; justify-items: start; }
.effective-list li:first-child { padding-top: 0; border-top: none; }
.effective-list strong { font-size: 13px; }
.effective-list p { margin: 0; color: var(--ink-3); font-size: 12px; }
.focus-panel { display: grid; gap: 11px; }
.focus-panel .panel-head { margin-bottom: 0; }
.focus-panel .eyebrow { margin-bottom: 4px; }
.focus-panel h2 { margin: 0; font-family: var(--serif); font-size: 21px; font-weight: 600; line-height: 1.35; }
.focus-meta { margin: -4px 0 0; color: var(--ink-3); font-size: 12px; }
.answer-box { padding: 12px 14px; border: 1px solid var(--line); border-radius: var(--radius-lg); background: var(--panel-2); }
.fact-title { margin: 0 0 6px; color: var(--ink-3); font-size: 12px; }
.answer-box p { margin: 0; font-size: 13px; line-height: 1.65; }
.answer-box .gap-line { margin-top: 6px; color: var(--amber-ink); font-size: 12px; }
.close-loop { padding-top: 10px; border-top: 1px solid var(--line); }
.close-loop h3 { margin: 0 0 8px; font-family: var(--serif); font-size: 13px; }
.close-loop p { display: grid; grid-template-columns: 44px 1fr; gap: 10px; margin: 4px 0; font-size: 12px; }
.close-loop strong { color: var(--teal); font-weight: 600; }
.close-loop span { color: var(--ink-2); }
.draft-form { display: grid; gap: 10px; }
.draft-form label { display: grid; gap: 4px; font-size: 12px; color: var(--ink-2); }
.draft-form input, .draft-form textarea, .draft-form select { width: 100%; box-sizing: border-box; }
.draft-form textarea { resize: vertical; font-family: inherit; }
.draft-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.draft-actions { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.draft-actions .fine { margin: 0; }
.revision-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 10px; }
.revision-card {
  border: 1px solid var(--line); border-radius: var(--radius-lg); padding: 14px 16px;
  display: grid; gap: 9px; background: var(--panel);
}
.revision-card.draft { border-left: 3px solid var(--amber); }
.revision-card.published { border-left: 3px solid var(--teal); }
.revision-card.rejected { border-left: 3px solid var(--rose); }
.rev-eyebrow { margin: 0; color: var(--teal); font-size: 11px; font-weight: 600; }
.rev-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.rev-head strong { font-family: var(--serif); font-size: 20px; font-weight: 600; overflow-wrap: anywhere; }
.rev-meta { display: flex; flex-wrap: wrap; gap: 4px 12px; margin: 0; color: var(--ink-3); font-size: 11px; }
.rev-body-preview { padding: 10px 12px; border: 1px solid var(--line); border-radius: var(--radius-md); background: var(--panel-2); }
.rev-body-preview p { margin: 0; color: var(--ink); font-size: 13px; line-height: 1.7; white-space: pre-wrap; overflow-wrap: anywhere; }
.rev-body summary { cursor: pointer; color: var(--ink-3); font-size: 11px; }
.rev-body pre {
  margin: 8px 0 0; padding: 10px; border-radius: var(--radius-md); background: var(--bg);
  white-space: pre-wrap; overflow-wrap: anywhere; font-family: inherit; font-size: 12px; line-height: 1.7; color: var(--ink-2);
}
.rev-path { list-style: none; margin: 0; padding: 0; display: flex; flex-wrap: wrap; gap: 6px 16px; font-size: 11px; }
.rev-path li { display: flex; align-items: center; gap: 6px; color: var(--ink-3); }
.rev-path .dot { width: 6px; height: 6px; border-radius: 50%; background: var(--line); }
.rev-path .done { color: var(--ink-2); }
.rev-path .done .dot { background: var(--teal); }
.rev-path .stopped .dot { background: var(--rose); }
.rev-path .waiting .dot { background: var(--amber); }
.rev-path .who { color: var(--teal); font-size: 11px; }
.rev-actions { display: flex; gap: 8px; margin-top: 2px; }
.rev-actions .btn.primary { color: #fff; background: var(--teal); border-color: var(--teal); }
.publish-state {
  display: flex; flex-wrap: wrap; gap: 4px 10px; align-items: baseline;
  margin: 0; padding: 8px 10px; border-radius: var(--radius-md);
  border: 1px solid var(--line); font-size: 12px; line-height: 1.6;
  background: var(--panel-2); color: var(--ink-2);
}
.publish-state strong { font-size: 13px; }
.publish-state.effective { background: var(--teal-wash); border-color: var(--teal-line-2); color: var(--teal); }
.publish-state.failed { background: var(--amber-soft); border-color: var(--amber-line); color: var(--amber-ink); }

@media (max-width: 960px) {
  .kb-layout { grid-template-columns: 1fr; }
  .kb-flow { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .flow-step::after { display: none; }
  .draft-grid { grid-template-columns: 1fr; }
}

@media (max-width: 640px) {
  .page-title div { display: block; }
  .page-title > div > span { display: block; margin-top: 3px; }
  .kb-flow { grid-template-columns: 1fr; }
  .panel { padding: 14px; }
}
</style>

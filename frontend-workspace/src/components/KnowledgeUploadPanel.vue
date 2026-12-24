<script setup lang="ts">
/**
 * AC-KB-1：Markdown/CSV FAQ 批量导入面板。
 *
 * <p>只负责表单、列表、预览与显式动作事件；上传字节、发布编排与错误文案都留在根组件，
 * 复用现有 `inFlight` / `kbNote` / `kbError` 口径。租户由登录令牌决定，页面没有租户输入框。
 */
import { ref } from 'vue'
import type {
  KnowledgeUploadBatch,
  KnowledgeUploadRequest,
  KnowledgeUploadSummary,
  KnowledgeUploadTrace,
} from '../api'
import { formatTime } from '../lib/format'
import { DOMAINS, INTENT_LABEL, POLICY_INTENTS } from '../lib/ui'

const props = defineProps<{
  uploads: KnowledgeUploadSummary[]
  loading: boolean
  error: string
  note: string
  detail: KnowledgeUploadBatch | null
  detailLoading: boolean
  selectedBatchId: string
  trace: KnowledgeUploadTrace | null
  inFlight: string
}>()

const emit = defineEmits<{
  refresh: []
  upload: [request: KnowledgeUploadRequest]
  preview: [batchId: string]
  publish: [batchId: string]
  rollback: [batchId: string]
  trace: [ruleId: string]
}>()

const selectedFile = ref<File | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const title = ref('')
const intent = ref('')
const domain = ref('')
const confirmRollback = ref('')

const STATE_LABEL: Record<string, string> = {
  DRAFT: '待发布',
  PENDING: '发布中',
  EFFECTIVE: '已生效',
  FAILED: '失败，可重试',
  ROLLING_BACK: '回滚中',
  ROLLED_BACK: '已回滚',
}

function fileChanged(event: Event) {
  const input = event.target as HTMLInputElement
  selectedFile.value = input.files?.[0] ?? null
}

function submitUpload() {
  const file = selectedFile.value
  if (!file || props.inFlight) return
  emit('upload', {
    file,
    title: title.value.trim(),
    intent: intent.value,
    domain: domain.value,
  })
  selectedFile.value = null
  if (fileInput.value) fileInput.value.value = ''
}

function stateLabel(state: string): string {
  return STATE_LABEL[state] ?? state
}

function stateTone(state: string): string {
  if (state === 'EFFECTIVE') return 'ok'
  if (state === 'FAILED' || state === 'ROLLED_BACK') return 'danger'
  if (state === 'PENDING' || state === 'ROLLING_BACK') return 'warn'
  return 'draft'
}

function canPublish(state: string): boolean {
  return state === 'DRAFT' || state === 'FAILED'
}

function canRollback(state: string): boolean {
  return state === 'EFFECTIVE'
}

function uploading(): boolean {
  return props.inFlight === 'kb:upload'
}

function previewing(batchId: string): boolean {
  return props.inFlight === `kb:upload-preview:${batchId}`
}

function publishing(batchId: string): boolean {
  return props.inFlight === `kb:upload-publish:${batchId}`
}

function rollingBack(batchId: string): boolean {
  return props.inFlight === `kb:upload-rollback:${batchId}`
}

function tracing(ruleId: string): boolean {
  return props.inFlight === `kb:upload-trace:${ruleId}`
}

function askRollback(batchId: string) {
  confirmRollback.value = batchId
}

function cancelRollback() {
  confirmRollback.value = ''
}

function doRollback(batchId: string) {
  confirmRollback.value = ''
  emit('rollback', batchId)
}

function shortRule(ruleId: string): string {
  return ruleId.length > 16 ? `${ruleId.slice(0, 12)}…` : ruleId
}
</script>

<template>
  <section class="kb-upload panel" aria-labelledby="kb-upload-title">
    <header class="panel-head upload-head">
      <div>
        <h3 id="kb-upload-title">FAQ 批量导入</h3>
        <span class="fine">Markdown / CSV → 切块预览 → 发布新纪元 → 可按引用回溯与回滚</span>
      </div>
      <button class="btn ghost" type="button" :disabled="!!inFlight" @click="emit('refresh')">
        {{ loading ? '刷新中…' : '刷新批次' }}
      </button>
    </header>

    <form class="upload-form" @submit.prevent="submitUpload">
      <label class="file-field">
        <span>FAQ 文件</span>
        <input
          ref="fileInput"
          type="file"
          accept=".md,.markdown,.csv,text/markdown,text/csv"
          :disabled="!!inFlight"
          @change="fileChanged"
        />
      </label>
      <label>
        <span>标题（可选）</span>
        <input v-model="title" type="text" maxlength="200" placeholder="Markdown 缺省标题；CSV 用 title 列" />
      </label>
      <label>
        <span>默认意图（可选）</span>
        <select v-model="intent">
          <option value="">按文件内容</option>
          <option v-for="item in POLICY_INTENTS" :key="item" :value="item">
            {{ INTENT_LABEL[item] ?? item }}
          </option>
        </select>
      </label>
      <label>
        <span>行业域（可选）</span>
        <select v-model="domain">
          <option value="">按文件内容</option>
          <option v-for="item in DOMAINS" :key="item" :value="item">{{ item }}</option>
        </select>
      </label>
      <button class="btn primary upload-submit" type="submit" :disabled="!selectedFile || !!inFlight">
        {{ uploading() ? '上传并校验中…' : '上传并生成预览' }}
      </button>
    </form>
    <p class="fine upload-hint">
      Markdown 支持 front matter 与 <code>##</code> 小节；CSV 表头固定为
      <code>title,body,intent,domain</code>。单文件上限 1 MiB / 200 条 / 500 块，租户始终取自登录令牌。
    </p>

    <p v-if="error" class="err upload-message" role="alert">{{ error }}</p>
    <p v-else-if="note" class="upload-note" role="status">{{ note }}</p>

    <div class="upload-grid">
      <section class="batch-section">
        <header class="sub-head">
          <strong>上传批次</strong>
          <span class="count">{{ uploads.length }}</span>
        </header>
        <p v-if="loading && !uploads.length" class="empty">正在读取上传批次…</p>
        <p v-else-if="!uploads.length" class="empty">还没有批量 FAQ。先上传一个 Markdown 或 CSV 文件。</p>
        <ul v-else class="batch-list">
          <li
            v-for="batch in uploads"
            :key="batch.batchId"
            class="batch-row"
            :class="{ active: batch.batchId === selectedBatchId }"
            :data-upload-batch="batch.batchId"
          >
            <div class="batch-main">
              <div class="batch-title">
                <strong>{{ batch.sourceName }}</strong>
                <span class="pill" :class="stateTone(batch.state)">{{ stateLabel(batch.state) }}</span>
              </div>
              <p class="batch-meta">
                <span class="mono">{{ batch.format }}</span>
                <span>{{ batch.entryCount }} 条</span>
                <span>{{ formatTime(batch.createdAt) }}</span>
                <span v-if="batch.publishTargetEpoch">纪元 {{ batch.publishTargetEpoch }}</span>
              </p>
              <p v-if="batch.publishError" class="err batch-error">{{ batch.publishError }}</p>
            </div>
            <div class="batch-actions">
              <button
                class="btn ghost"
                type="button"
                :disabled="!!inFlight"
                @click="emit('preview', batch.batchId)"
              >
                {{ previewing(batch.batchId) ? '读取中…' : '预览切块' }}
              </button>
              <button
                v-if="canPublish(batch.state)"
                class="btn primary"
                type="button"
                :disabled="!!inFlight"
                @click="emit('publish', batch.batchId)"
              >
                {{ publishing(batch.batchId) ? '发布中…' : batch.state === 'FAILED' ? '重试发布' : '发布并生效' }}
              </button>
              <template v-if="canRollback(batch.state)">
                <template v-if="confirmRollback === batch.batchId">
                  <button
                    class="btn danger"
                    type="button"
                    :disabled="!!inFlight"
                    @click="doRollback(batch.batchId)"
                  >
                    {{ rollingBack(batch.batchId) ? '回滚中…' : '确认回滚' }}
                  </button>
                  <button class="link" type="button" :disabled="!!inFlight" @click="cancelRollback">取消</button>
                </template>
                <button
                  v-else
                  class="btn ghost rollback-trigger"
                  type="button"
                  :disabled="!!inFlight"
                  @click="askRollback(batch.batchId)"
                >
                  回滚批次
                </button>
              </template>
            </div>
          </li>
        </ul>
      </section>

      <section class="preview-section">
        <header class="sub-head">
          <strong>切块预览与引用回溯</strong>
          <span v-if="detail" class="count">{{ detail.chunkCount }} 块</span>
        </header>
        <p v-if="detailLoading" class="empty">正在重新计算预览…</p>
        <p v-else-if="!detail" class="empty">选择左侧批次的「预览切块」，查看与实际发布一致的 ruleId。</p>
        <template v-else>
          <div class="preview-head">
            <div>
              <strong>{{ detail.sourceName }}</strong>
              <p class="batch-meta">
                <span class="pill" :class="stateTone(detail.state)">{{ stateLabel(detail.state) }}</span>
                <span>{{ detail.entryCount }} 条 FAQ</span>
                <span class="mono">{{ detail.batchId }}</span>
              </p>
            </div>
            <span class="fine">{{ detail.format }} · 发布与预览共用同一套切分</span>
          </div>
          <ul class="chunk-list">
            <li v-for="chunk in detail.chunks" :key="chunk.ruleId" class="chunk-card">
              <header class="chunk-head">
                <strong>{{ chunk.headingPath }}</strong>
                <button
                  v-if="detail.state === 'EFFECTIVE'"
                  class="btn ghost"
                  type="button"
                  :disabled="!!inFlight"
                  :title="'按 ruleId 回溯：' + chunk.ruleId"
                  @click="emit('trace', chunk.ruleId)"
                >
                  {{ tracing(chunk.ruleId) ? '回溯中…' : '回溯引用' }}
                </button>
              </header>
              <p class="chunk-text">{{ chunk.text }}</p>
              <p class="chunk-id mono">
                {{ chunk.doc }} · ruleId {{ shortRule(chunk.ruleId) }}
              </p>
            </li>
          </ul>
          <p v-if="detail.state !== 'EFFECTIVE'" class="fine">
            批次发布生效后，这里才能按 ruleId 回溯买家引用的来源。
          </p>
        </template>

        <section v-if="trace" class="trace-card" aria-label="引用回溯结果">
          <p class="eyebrow">引用回溯</p>
          <strong>{{ trace.title }}</strong>
          <dl class="trace-grid">
            <dt>批次</dt>
            <dd class="mono">{{ trace.batchId }}</dd>
            <dt>来源</dt>
            <dd>{{ trace.sourceName }}</dd>
            <dt>条目</dt>
            <dd class="mono">{{ trace.entryId }}</dd>
            <dt>文档</dt>
            <dd class="mono">{{ trace.doc }}</dd>
            <dt>路径</dt>
            <dd>{{ trace.headingPath }}</dd>
            <dt>纪元</dt>
            <dd>发布 {{ trace.publishTargetEpoch ?? '—' }} · 当前 {{ trace.currentKbEpoch }}</dd>
          </dl>
          <p class="chunk-id mono">{{ trace.ruleId }}</p>
        </section>
      </section>
    </div>
  </section>
</template>

<style scoped>
.kb-upload {
  margin-top: 12px;
  display: grid;
  gap: 10px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  padding: 14px 16px;
}
.panel-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.panel-head h3 { margin: 0 0 2px; font-size: 14px; }
.upload-head > div { display: grid; gap: 2px; }
.upload-form {
  display: grid;
  grid-template-columns: minmax(210px, 1.35fr) minmax(150px, 1fr) minmax(130px, .8fr) minmax(130px, .8fr) auto;
  gap: 9px;
  align-items: end;
  padding: 10px;
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  background: var(--panel-2);
}
.upload-form label { display: grid; gap: 4px; font-size: 11px; color: var(--ink-3); min-width: 0; }
.upload-form input[type='text'], .upload-form select {
  width: 100%;
  min-width: 0;
  padding: 6px 8px;
  border: 1px solid var(--line);
  border-radius: var(--radius-md);
  background: var(--panel);
  color: var(--ink);
  font: inherit;
  font-size: 12px;
}
.upload-form input[type='file'] { max-width: 100%; font-size: 12px; }
.upload-submit { min-height: 32px; white-space: nowrap; }
.upload-hint { margin: 0; line-height: 1.55; }
.upload-message, .upload-note { margin: 0; padding: 7px 10px; border-radius: var(--radius-md); font-size: 12px; }
.upload-note { color: var(--teal); background: var(--teal-wash); border: 1px solid var(--teal-line); }
.upload-grid { display: grid; grid-template-columns: minmax(300px, .9fr) minmax(0, 1.35fr); gap: 12px; align-items: start; }
.batch-section, .preview-section { display: grid; gap: 7px; min-width: 0; }
.sub-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.sub-head strong { font-size: 13px; }
.count {
  padding: 1px 7px; border-radius: var(--radius-full); background: var(--teal-soft);
  border: 1px solid var(--teal-line); color: var(--teal); font-size: 11px;
}
.batch-list, .chunk-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 7px; }
.batch-row {
  border: 1px solid var(--line);
  border-left: 3px solid transparent;
  border-radius: var(--radius-lg);
  padding: 8px 9px;
  background: var(--panel-2);
  display: grid;
  gap: 7px;
}
.batch-row.active { border-left-color: var(--teal); background: var(--teal-wash); }
.batch-title { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.batch-title strong { overflow-wrap: anywhere; font-size: 13px; }
.batch-meta { margin: 3px 0 0; display: flex; flex-wrap: wrap; gap: 4px 9px; color: var(--ink-3); font-size: 11px; align-items: center; }
.batch-error { margin: 4px 0 0; font-size: 11px; }
.batch-actions { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
.pill { font-size: 11px; border-radius: var(--radius-full); padding: 1px 8px; border: 1px solid transparent; }
.pill.ok { color: var(--teal); background: var(--teal-soft); border-color: var(--teal-line); }
.pill.warn, .pill.draft { color: var(--amber-ink); background: var(--amber-soft); border-color: var(--amber-line); }
.pill.danger { color: var(--rose); background: var(--rose-soft); border-color: var(--rose-line); }
.preview-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.preview-head strong { font-size: 13px; }
.chunk-card, .trace-card {
  border: 1px solid var(--line);
  border-radius: var(--radius-lg);
  padding: 9px 10px;
  background: var(--panel-2);
  display: grid;
  gap: 5px;
}
.chunk-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.chunk-head strong { font-size: 12px; }
.chunk-text { margin: 0; font-size: 12px; line-height: 1.55; white-space: pre-wrap; overflow-wrap: anywhere; }
.chunk-id { margin: 0; color: var(--ink-3); font-size: 10px; overflow-wrap: anywhere; }
.trace-card { border-color: var(--teal-line); background: var(--teal-wash); }
.trace-card .eyebrow { margin: 0; }
.trace-card > strong { font-size: 13px; }
.trace-grid { margin: 2px 0 0; display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 3px 9px; font-size: 11px; }
.trace-grid dt { color: var(--ink-3); }
.trace-grid dd { margin: 0; overflow-wrap: anywhere; }
.btn.danger { color: var(--rose); border-color: var(--rose-line); background: var(--rose-soft); }
.rollback-trigger { color: var(--rose); }
@media (max-width: 1080px) {
  .upload-form { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .upload-submit { grid-column: 1 / -1; }
}
@media (max-width: 820px) {
  .upload-grid { grid-template-columns: 1fr; }
}
</style>

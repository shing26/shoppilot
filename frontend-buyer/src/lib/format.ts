/**
 * 买家页的文案与轨迹整理（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>这里只放**没有状态**的东西：状态标签、时间文案、Agent 轨迹折叠。
 * 任何需要读写 ref 的逻辑都留在 `App.vue`——组件与工具模块都不持有页面状态。
 *
 * <p>时间格式与计数的实现下沉到 `frontend-shared`；本文件保留买家自己的兜底文案
 * （空时间显示空串，而不是坐席端的 `—`）。
 */
import { formatStamp } from 'frontend-shared'
import type { AgentRunStep } from '../api'
import { minutesLeft, type CitationDetail, type Ticket } from '../types'

/** 一条对话消息。流式回答**原地修改**这个对象，所以它必须按引用传递。 */
export interface ChatMessage {
  role: 'user' | 'assistant'
  text: string
  /** 本次回答的网关 answerId（= traceId），用于刷新后回读服务端轨迹。 */
  answerId?: string
  pending?: boolean
  note?: string
  citations?: CitationDetail[]
  /** 重试时复用原问题，不要求用户再打一遍。 */
  retryQuery?: string
  stopped?: boolean
  failed?: boolean
  /** Agent 运行轨迹：只显示面客可读的步骤，不展示内部 state detail。 */
  trace?: AgentRunStep[]
  /**
   * 这条回答属于哪次会话（round45 票 191）。
   *
   * <p>点踩要按**当次回答**回指，而不是页面级「最后一次问」。一次打开里可能问了好几轮，
   * 会话 ID 记在生成它的那条回答上，才不会把第三轮的赞记到第一轮头上。
   */
  conversationId?: string
  /** 已投的显式反馈；空表示还没评过。 */
  feedback?: 'UP' | 'DOWN'
  /** `sending` 期间按钮锁住；`done` 之后换成一句回执。 */
  feedbackState?: 'sending' | 'done'
  feedbackError?: string
}

/** 服务端留档的轨迹步；只含状态名与相对上一步的耗时。 */
export interface ServerRunTraceStep {
  state: string
  elapsedMillis?: number
}

/** 服务端留档的 plan 执行事实；不含工具入参。 */
export interface ServerRunPlanStep {
  tool: string
  status?: string
  latencyMillis?: number
  attempt?: number
  reflection?: boolean
}

export interface ServerRunCitation {
  ruleId?: string
  heading?: string
  doc?: string
}

/** GET /api/v1/support/runs/{answerId} 的返回形状。 */
export interface ServerAgentRun {
  answerId: string
  tenantId?: string
  customerId?: string
  conversationId?: string
  intent?: string | null
  fallbackReason?: string | null
  cacheLayer?: string | null
  degraded?: boolean
  promptVersion?: string | null
  trace?: ServerRunTraceStep[]
  plan?: ServerRunPlanStep[]
  citations?: ServerRunCitation[]
  createdAt?: string
}

const SERVER_STATE_LABEL: Record<string, string> = {
  INTAKE: '接收请求',
  TRIAGE: '识别意图',
  CACHE_READ: '查询缓存',
  RETRIEVE: '检索政策条款',
  PLAN: '组织回答',
  TOOL_EXEC: '调用业务系统',
  SLOT_ASK: '补充必要信息',
  REPLY: '生成回复',
  CACHE_WRITE: '写入缓存',
  FALLBACK: '转人工兜底',
}

export function serverStateLabel(state: string): string {
  return SERVER_STATE_LABEL[state] ?? state
}

export function serverRunDuration(run: ServerAgentRun): string {
  const total = (run.trace ?? []).reduce((sum, step) => sum + (step.elapsedMillis ?? 0), 0)
  if (total <= 0) return ''
  return total < 1000 ? `${total}ms` : `${(total / 1000).toFixed(1)}s`
}

export function serverPlanText(step: ServerRunPlanStep): string {
  const status = step.status ? ` · ${step.status}` : ''
  const latency = typeof step.latencyMillis === 'number' ? ` · ${step.latencyMillis}ms` : ''
  const reflection = step.reflection ? ' · 反思重试' : ''
  return `${step.tool}${status}${latency}${reflection}`
}

export const ORDER_STATUS_LABEL: Record<string, string> = {
  CREATED: '待付款',
  PAID: '待发货',
  SHIPPED: '运输中',
  DELIVERED: '已送达',
  COMPLETED: '已完成',
  CANCELLED: '已取消',
  REFUNDING: '退款中',
  REFUNDED: '已退款',
}

/**
 * 买家看到的回复预期：只说大致时段，不把内部 SLA 倒计时与超时戳搬进对话。
 * 判读仍走共享的 `minutesLeft`，只是换成买家语言；工单状态一个字没动。
 */
export function slaText(ticket: Ticket, now: number): string {
  if (ticket.escalatedAt) return '已加急跟进，请稍等'
  const left = minutesLeft(ticket.slaDeadline, now)
  if (left === null) return '预计 24 小时内回复'
  if (left <= 0) return '我们正在加紧处理，稍后答复你'
  if (left <= 60) return '预计 1 小时内回复'
  if (left <= 240) return '预计 4 小时内回复'
  if (left <= 1440) return '预计 24 小时内回复'
  return `预计 ${Math.ceil(left / 1440)} 天内回复`
}

/** 工单来源的产品化说法；未知来源原样显示，不吞掉信息。 */
export function channelLabel(channel: string | null | undefined): string {
  const labels: Record<string, string> = { web: '网页', app: 'App', miniapp: '小程序', webhook: 'Webhook', email: '邮件' }
  return channel ? (labels[channel] ?? channel) : '网页'
}

export function reasonLabel(reason: string | null): string {
  const labels: Record<string, string> = {
    TOOL_UNAVAILABLE: '系统暂时无法回答',
    USER_REQUESTED: '你要求转人工',
    LLM_TIMEOUT: '模型响应超时',
    LLM_UNAVAILABLE: '模型暂不可用',
    TOOL_ROUNDS_EXHAUSTED: '工具调用未完成',
    BUDGET_EXCEEDED: '今日模型额度用尽',
    REFUND_APPROVAL: '退款待审核',
    EMAIL_REPLY: '邮件回执',
    FEEDBACK_REVIEW: '反馈复核',
  }
  return reason ? (labels[reason] ?? reason) : '人工处理'
}

export const TOOL_STATUS_LABEL: Record<string, string> = {
  OK: '成功',
  NOT_FOUND: '未找到',
  STATE_NOT_ALLOWED: '当前状态不允许',
  PENDING_APPROVAL: '待人工审核',
  IDEMPOTENT_REPLAY: '已处理过',
  TIMEOUT: '响应超时',
  UNAVAILABLE: '暂不可用',
}

export function agentStepText(step: AgentRunStep): string {
  if (step.kind === 'tool_result') {
    return `业务系统返回${TOOL_STATUS_LABEL[step.status ?? ''] ?? (step.status || '结果')}`
  }
  if (step.kind === 'fallback') return '已转人工兜底，工单会出现在侧栏'
  return step.label
}

export function appendAgentStep(target: ChatMessage, step: AgentRunStep) {
  const trace = target.trace ?? []
  const previous = trace[trace.length - 1]
  // 状态机可能连续发同名状态；对用户来说那是同一件事，去重后再展示。
  if (previous && step.kind === 'state' && previous.kind === 'state' && previous.label === step.label) {
    return
  }
  target.trace = [...trace, { ...step, at: Date.now() }]
}

export interface AgentPhase {
  key: string
  title: string
  hint: string
  steps: AgentRunStep[]
}

/** 把内部 trace 折成三段人话：理解 → 调用 → 回复。 */
export function agentPhases(trace: AgentRunStep[]): AgentPhase[] {
  const phases: AgentPhase[] = [
    { key: 'understand', title: '理解需求', hint: '识别意图与政策', steps: [] },
    { key: 'act', title: '调用系统', hint: '查订单 / 物流 / 办理', steps: [] },
    { key: 'reply', title: '生成回复', hint: '汇总结果与引用', steps: [] },
  ]
  const isActStep = (step: AgentRunStep) =>
    step.kind === 'tool' || step.kind === 'tool_result' || step.kind === 'fallback'
    || (step.kind === 'state' && (step.label.includes('调用业务系统') || step.label.includes('调用工具')))
  const actIndexes = trace
    .map((step, index) => ({ step, index }))
    .filter(({ step }) => isActStep(step))
    .map(({ index }) => index)
  const firstAct = actIndexes.length ? actIndexes[0] : -1
  const lastAct = actIndexes.length ? actIndexes[actIndexes.length - 1] : -1
  trace.forEach((step, index) => {
    if (step.kind === 'plan') return
    let phase: AgentPhase
    if (isActStep(step)) {
      phase = phases[1]
    } else if (firstAct >= 0 && index > lastAct) {
      phase = phases[2]
    } else if (firstAct < 0 && (step.label.includes('生成回复') || step.label.includes('写入缓存'))) {
      phase = phases[2]
    } else {
      phase = phases[0]
    }
    phase.steps.push(step)
  })
  return phases.filter((phase) => phase.steps.length)
}

/** plan 事件把步骤串成一句“计划：A → B”，这里拆成 checklist。 */
export function agentPlanSteps(trace: AgentRunStep[]): string[] {
  const plan = trace.find((step) => step.kind === 'plan')
  if (!plan) return []
  return plan.label
    .replace(/^计划[:：]\s*/, '')
    .split('→')
    .map((item) => item.trim())
    .filter(Boolean)
}

export function agentDuration(trace: AgentRunStep[]): string {
  const times = trace.map((step) => step.at).filter((value): value is number => typeof value === 'number')
  if (times.length < 2) return ''
  const elapsed = Math.max(...times) - Math.min(...times)
  if (elapsed < 1000) return `${elapsed}ms`
  return `${(elapsed / 1000).toFixed(1)}s`
}

export function agentStepTone(step: AgentRunStep): string {
  if (step.kind === 'fallback') return 'danger'
  if (step.kind === 'tool_result') {
    if (step.status === 'OK' || step.status === 'PENDING_APPROVAL') return 'ok'
    if (step.status === 'TIMEOUT' || step.status === 'UNAVAILABLE') return 'danger'
    return 'warn'
  }
  return 'neutral'
}

/** 工单时间线用的短时间：同城演示只显示月-日 时:分，不引入日期库。 */
export function formatTime(value: string | null | undefined): string {
  return formatStamp(value) ?? ''
}

/** 一组同文档的依据。`doc` 为空时归到空串组，渲染层给一句兜底文案。 */
export interface CitationGroup {
  doc: string
  items: CitationDetail[]
}

/**
 * 依据按文档分组（round44 票 190）。
 *
 * <p>检索结果本来就是「同一份政策里的若干小节」，平铺成一列会让人数不出「依据了几份」。
 * 组内保持后端给的顺序（相关度序），组间按首次出现排——重排过一次就等于替检索器重排。
 */
export function groupCitations(citations: CitationDetail[] | undefined): CitationGroup[] {
  const groups = new Map<string, CitationDetail[]>()
  for (const citation of citations ?? []) {
    const doc = citation.doc ?? ''
    const bucket = groups.get(doc)
    if (bucket) bucket.push(citation)
    else groups.set(doc, [citation])
  }
  return [...groups].map(([doc, items]) => ({ doc, items }))
}

function escapeHtml(value: string): string {
  return value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function inlineMarkdown(value: string): string {
  return value
    .replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>')
    .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>')
    .replace(/`([^`]+)`/g, '<code>$1</code>')
}

/**
 * 把模型回答里常见的 Markdown 子集渲染成安全 HTML。
 *
 * <p>模型输出经常带 `**加粗**`、有序/无序列表。原样塞进气泡会露出一串星号，
 * 观感像调试输出。这里**先整体转义再插入固定标签**，不引入第三方渲染器，
 * 也不支持链接或原始 HTML——回答内容不可信，渲染层不能成为注入面。
 *
 * <p>只覆盖产品里实际出现的子集：粗体、斜体、行内代码、`-`/`•`/`*` 列表与 `1.` 步骤。
 * 未闭合的 `**` 在流式过程中会原样显示，等闭合后再变粗体。
 */
export function renderMarkdown(text: string): string {
  if (!text) return ''
  const lines = escapeHtml(text).replace(/\r\n?/g, '\n').split('\n')
  const out: string[] = []
  let list: 'ul' | 'ol' | null = null

  const closeList = () => {
    if (!list) return
    out.push(`</${list}>`)
    list = null
  }

  for (const raw of lines) {
    const line = raw.trimEnd()
    if (!line.trim()) {
      closeList()
      continue
    }
    const bullet = line.match(/^\s*[-•*]\s+(.*)$/)
    if (bullet) {
      if (list !== 'ul') {
        closeList()
        out.push('<ul>')
        list = 'ul'
      }
      out.push(`<li>${inlineMarkdown(bullet[1])}</li>`)
      continue
    }
    const numbered = line.match(/^\s*(\d+)[.)]\s+(.*)$/)
    if (numbered) {
      if (list !== 'ol') {
        closeList()
        out.push('<ol>')
        list = 'ol'
      }
      out.push(`<li value="${numbered[1]}">${inlineMarkdown(numbered[2])}</li>`)
      continue
    }
    closeList()
    out.push(`<p>${inlineMarkdown(line)}</p>`)
  }
  closeList()
  return out.join('')
}

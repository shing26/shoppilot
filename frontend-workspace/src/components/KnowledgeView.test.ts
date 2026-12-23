/**
 * 知识修订的发布人署名（B7-A）。
 *
 * <p>`RevisionView` 不含 actor，页面只标得出「本次会话里当前账号做的动作」。
 * 这里用 SSR 输出核对公开 props 的渲染结果，不 mock 组件内部实现。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import KnowledgeView from './KnowledgeView.vue'
import type { FeedbackItem, KnowledgeRevision, RevisionDraft } from '../api'

const draft: RevisionDraft = {
  title: '',
  body: '',
  intent: 'POLICY_RETURN',
  domain: 'ECOMMERCE',
  scope: 'SHOP',
}

function revision(overrides: Partial<KnowledgeRevision> = {}): KnowledgeRevision {
  return {
    id: 'rev-1',
    tenantId: 'T001',
    feedbackId: 'fb-1',
    title: '七天无理由退货的适用范围',
    body: '正文',
    intent: 'POLICY_RETURN',
    domain: 'ECOMMERCE',
    scope: 'SHOP',
    status: 'PUBLISHED',
    createdAt: '2026-09-01T10:00:00Z',
    publishedAt: '2026-09-02T10:00:00Z',
    rejectedAt: null,
    ...overrides,
  }
}

const baseProps = {
  feedback: [] as FeedbackItem[],
  feedbackLoading: false,
  feedbackError: '',
  reviewed: [] as FeedbackItem[],
  reviewedTotal: 0,
  draftFeedbackId: '',
  draft,
  revisions: [] as KnowledgeRevision[],
  revisionsLoading: false,
  revisionsError: '',
  publishedIds: [] as readonly string[],
  inFlight: '',
  locateFeedbackId: '',
  locateSeq: 0,
}

function feedback(id: string, overrides: Partial<FeedbackItem> = {}): FeedbackItem {
  return {
    id,
    verdict: 'DOWN',
    reason: '答案没答到点上',
    signals: '',
    ruleIds: '',
    ticketId: null,
    reviewTicketId: null,
    reviewStatus: 'PENDING',
    createdAt: '2026-09-01T10:00:00Z',
    ...overrides,
  }
}

/** 取某条待复核反馈的整段 `<li>`；按 data 属性定位，避免依赖 class 拼接顺序。 */
function reviewRowOf(html: string, id: string): string {
  const marker = `data-feedback-id="${id}"`
  const at = html.indexOf(marker)
  if (at < 0) return ''
  const start = html.lastIndexOf('<li', at)
  const end = html.indexOf('</li>', at)
  return html.slice(start, end)
}

function render(overrides: Partial<typeof baseProps> = {}) {
  return renderToString(createSSRApp(KnowledgeView, { ...baseProps, ...overrides }))
}

/**
 * 取出某条修订的卡片 HTML。
 *
 * <p>Vue SSR 把动态 class 排在静态 class 前面（`class="published revision-card"`），
 * 所以按 `revision-card` 切段，而不是按开标签前缀切。
 */
function cardOf(html: string, revisionId: string): string {
  return html
    .split('revision-card')
    .find((part) => part.includes(`>${revisionId}<`)) ?? ''
}

describe('KnowledgeView 发布人署名', () => {
  it('历史发布的修订只显示发布时间，不署当前账号', async () => {
    const html = await render({
      revisions: [revision({ id: 'rev-history' })],
      publishedIds: [],
    })
    const card = cardOf(html, 'rev-history')

    expect(card).toContain('rev-history')
    expect(card).toContain('发布')
    expect(card).toContain('已发布')
    // 仅仅存在 publishedAt 说明不了是谁发的：历史/他人发布不能署当前账号。
    expect(card).not.toContain('当前账号')
    expect(html).not.toContain('当前账号')
  })

  it('只有本会话本人发布的修订署当前账号', async () => {
    const html = await render({
      revisions: [revision({ id: 'rev-mine' }), revision({ id: 'rev-other' })],
      publishedIds: ['rev-mine'],
    })

    expect(cardOf(html, 'rev-mine')).toContain('当前账号')
    expect(cardOf(html, 'rev-other')).not.toContain('当前账号')
    expect(html.match(/当前账号/g)?.length).toBe(1)
  })

  it('发布成功并重新拉取列表后，标记仍在本会话内', async () => {
    const before = await render({
      revisions: [revision({ id: 'rev-1', status: 'DRAFT', publishedAt: null })],
    })
    expect(cardOf(before, 'rev-1')).toContain('待发布')
    expect(cardOf(before, 'rev-1')).not.toContain('当前账号')

    // 发布成功：App.vue 登记该 id，随后 `refreshKnowledgeRevisions()` 用服务端新数组替换列表。
    const publishedIds = ['rev-1']
    const afterPublish = await render({ revisions: [revision({ id: 'rev-1' })], publishedIds })
    const afterRefresh = await render({ revisions: [revision({ id: 'rev-1' })], publishedIds })

    expect(cardOf(afterPublish, 'rev-1')).toContain('当前账号')
    expect(cardOf(afterRefresh, 'rev-1')).toContain('当前账号')
  })

  it('登出或换号清空标记后，同一条修订不再署当前账号', async () => {
    const signed = await render({
      revisions: [revision({ id: 'rev-1' })],
      publishedIds: ['rev-1'],
    })
    const afterSwitch = await render({
      revisions: [revision({ id: 'rev-1' })],
      publishedIds: [],
    })

    expect(cardOf(signed, 'rev-1')).toContain('当前账号')
    // 重新登录同一账号也不恢复历史标记：标记只认本会话动作，清空后从空集合开始。
    expect(cardOf(afterSwitch, 'rev-1')).not.toContain('当前账号')
  })

  it('待发布与已驳回形态与 base 一致', async () => {
    const html = await render({
      revisions: [
        revision({ id: 'rev-draft', status: 'DRAFT', publishedAt: null }),
        revision({ id: 'rev-rejected', status: 'REJECTED', publishedAt: null, rejectedAt: '2026-09-03T10:00:00Z' }),
      ],
      // 即使标记里混入了非 PUBLISHED 的 id，也不该出现在这两张卡上。
      publishedIds: ['rev-draft', 'rev-rejected'],
    })
    const draftCard = cardOf(html, 'rev-draft')
    const rejectedCard = cardOf(html, 'rev-rejected')

    expect(draftCard).toContain('待发布')
    expect(draftCard).toContain('rev-actions')
    expect(draftCard.match(/<button/g)?.length).toBe(2)
    expect(draftCard).not.toContain('当前账号')
    expect(draftCard).not.toContain('已发布，但')

    expect(rejectedCard).toContain('已驳回')
    expect(rejectedCard).toContain('驳回')
    expect(rejectedCard).not.toContain('待发布')
    expect(rejectedCard.match(/<button/g) ?? []).toEqual([])
    expect(rejectedCard).not.toContain('当前账号')
    expect(rejectedCard).not.toContain('已发布，但')
  })
})

describe('KnowledgeView 发布三态（B14-SP / ADR 0092 / AC5）', () => {
  it('PENDING：显示「发布中…」，不显示重试', async () => {
    const html = await render({
      revisions: [revision({ id: 'rev-pending', publishState: 'PENDING', publishTargetEpoch: null })],
    })
    const card = cardOf(html, 'rev-pending')

    expect(card).toContain('发布中…')
    expect(card).toContain('data-publish-state="PENDING"')
    expect(card).not.toContain('重试发布')
    expect(card).not.toContain('已生效（纪元')
  })

  it('EFFECTIVE：显示「已生效（纪元 N）」，终态不给重试按钮', async () => {
    const html = await render({
      revisions: [revision({ id: 'rev-effective', publishState: 'EFFECTIVE', publishTargetEpoch: 7 })],
    })
    const card = cardOf(html, 'rev-effective')

    expect(card).toContain('已生效（纪元 7）')
    expect(card).toContain('data-publish-state="EFFECTIVE"')
    expect(card).not.toContain('重试发布')
    expect(card).not.toContain('发布中…')
  })

  it('FAILED：显示「失败，可重试」、失败原因与重试按钮', async () => {
    const html = await render({
      revisions: [revision({
        id: 'rev-failed',
        publishState: 'FAILED',
        publishTargetEpoch: 8,
        publishError: 'ES 索引失败（测试 seam）',
      })],
    })
    const card = cardOf(html, 'rev-failed')

    expect(card).toContain('失败，可重试')
    expect(card).toContain('ES 索引失败（测试 seam）')
    expect(card).toContain('重试发布')
    expect(card.match(/<button/g)?.length).toBe(1)
  })

  it('历史行（publishState 为 null）只显示已发布，不冒充已生效', async () => {
    const html = await render({
      revisions: [revision({ id: 'rev-legacy', publishState: null, publishTargetEpoch: null })],
    })
    const card = cardOf(html, 'rev-legacy')

    expect(card).toContain('已发布')
    expect(card).not.toContain('已生效')
    expect(card).not.toContain('重试发布')
    expect(card).toContain('data-publish-state="LEGACY"')
  })

  it('旧的「重跑 ingest / 发布不立即生效」口径零残留', async () => {
    const html = await render({
      revisions: [
        revision({ id: 'rev-1', publishState: 'EFFECTIVE', publishTargetEpoch: 9 }),
        revision({ id: 'rev-2', status: 'DRAFT', publishedAt: null, publishState: null }),
      ],
    })

    expect(html).not.toContain('重跑 ingest')
    expect(html).not.toContain('发布不立即生效')
    expect(html).not.toContain('不立即生效')
  })
})

describe('KnowledgeView 定位待复核反馈（B13）', () => {
  it('locateFeedbackId 命中的行带 locate-target 与行标识', async () => {
    const html = await render({
      feedback: [feedback('fb-1'), feedback('fb-2')],
      locateFeedbackId: 'fb-2',
    })
    const target = reviewRowOf(html, 'fb-2')

    expect(target).toContain('locate-target')
    expect(target).toContain('data-feedback-id="fb-2"')
    expect(target).toContain('id="feedback-row-fb-2"')
    expect(reviewRowOf(html, 'fb-1')).not.toContain('locate-target')
  })

  it('locateFeedbackId 为空时两行都不高亮，但行标识仍在', async () => {
    const html = await render({
      feedback: [feedback('fb-1'), feedback('fb-2')],
      locateFeedbackId: '',
    })

    expect(reviewRowOf(html, 'fb-1')).not.toContain('locate-target')
    expect(reviewRowOf(html, 'fb-2')).not.toContain('locate-target')
    expect(html).toContain('data-feedback-id="fb-1"')
    expect(html).toContain('data-feedback-id="fb-2"')
  })
})

describe('KnowledgeView 右栏详情卡（item 262 契约 6-3）', () => {
  it('按契约顺序展示原回答框、缺口红字、附稿、依据条款、发布/退回、署名与闭环记录', async () => {
    const item = feedback('fb-draft', {
      reviewStatus: 'REVIEWED',
      signals: 'negative',
      ruleIds: `${'a'.repeat(64)},${'b'.repeat(64)}`,
    })
    const draftRevision = revision({
      id: 'rev-draft',
      feedbackId: 'fb-draft',
      status: 'DRAFT',
      publishedAt: null,
      title: '生鲜理赔需要先拍照留存',
      body: '生鲜坏果先拍照留存，再带订单申请理赔；照片随工单提交。',
    })

    const html = await render({
      reviewed: [item],
      reviewedTotal: 1,
      revisions: [draftRevision],
    })

    // 6-3：右栏详情卡必须自带原回答框与缺口红字，而不是只在左列表写「缺口线索」。
    expect(html).toContain('原回答（点踩对象）')
    expect(html).toContain('缺口：答案没答到点上')
    expect(html).toContain('class="gap-line"')
    expect(html).toContain('附稿（发布后生效的新口径）')
    expect(html).toContain('生鲜理赔需要先拍照留存')
    expect(html).toContain('依据条款')
    expect(html).toContain('class="clause-chip"')
    expect(html).toContain('发布并生效')
    expect(html).toContain('退回重写')
    expect(html).toContain('发布署名取自登录账号')
    expect(html).toContain('闭环记录')
    // 已附稿的行不再误写成「正在附稿」。
    expect(html).toContain('已附稿 · 待发布')
    expect(html).not.toContain('正在附稿')
  })

  it('没有附稿时仍保留原回答框、条款空态与附稿入口，不伪造发布按钮', async () => {
    const item = feedback('fb-pending', { reviewStatus: 'PENDING' })
    const html = await render({ feedback: [item], reviewed: [] })

    expect(html).toContain('原回答（点踩对象）')
    expect(html).toContain('缺口：答案没答到点上')
    expect(html).toContain('依据条款')
    expect(html).toContain('尚未附稿')
    expect(html).toContain('给这条附稿')
    expect(html).not.toContain('发布并生效')
  })
})

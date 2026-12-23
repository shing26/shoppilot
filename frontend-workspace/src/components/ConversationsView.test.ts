/**
 * 渠道会话视图的文案渲染（B9-A，审计 #6）。
 *
 * <p>沿用 `src/App.test.ts` 的 SSR 先例：本仓 0-token 门禁不带 jsdom / `@vue/test-utils`，
 * 纯展示 SFC 用 `renderToString` 就能如实核对渲染结果。这里分别渲染一条飞书会话与一条
 * 网页访客会话，断言渠道标签、placeholder 与按钮各说各的，不再一律称飞书。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import ConversationsView from './ConversationsView.vue'
import type { ChannelConversation } from '../api'
import type { Ticket } from '../types'

function conversationOf(channel: string, overrides: Partial<ChannelConversation> = {}): ChannelConversation {
  return {
    conversationId: `${channel}:c-1`,
    channel,
    tenantId: 'T001',
    customerId: 'C001',
    status: 'AGENT',
    assignee: '坐席甲',
    unread: 0,
    messages: [
      { role: 'user', text: '在吗', at: '2026-12-01T10:00:00Z' },
      { role: 'agent', text: '在的', at: '2026-12-01T10:01:00Z' },
    ],
    lastMessage: '在的',
    lastAt: '2026-12-01T10:01:00Z',
    handoffTicketId: null,
    ...overrides,
  }
}

async function renderView(options: {
  conversations: ChannelConversation[]
  selectedConversation: ChannelConversation | null
  tickets?: Ticket[]
}): Promise<string> {
  return renderToString(createSSRApp(ConversationsView, {
    conversations: options.conversations,
    selectedConversation: options.selectedConversation,
    selectedConversationId: options.selectedConversation?.conversationId ?? '',
    conversationLoading: false,
    notificationsEnabled: true,
    soundEnabled: true,
    conversationInFlight: '',
    reply: '',
    tickets: options.tickets ?? [],
  }))
}

function ticketOf(overrides: Partial<Ticket> = {}): Ticket {
  return {
    id: 'T1798022066303-e',
    tenantId: 'T001',
    customerId: 'C001',
    reason: 'DEGRADE',
    userQuery: '订单 90001 的退款什么时候到账？',
    status: 'OPEN',
    priority: 'normal',
    createdAt: '2026-12-01T10:00:00Z',
    source: 'DEGRADE',
    queue: 'ESCALATION',
    assignee: null,
    slaDeadline: null,
    escalatedAt: null,
    transcript: '',
    payload: null,
    ...overrides,
  }
}

describe('渠道会话文案（B9-A）', () => {
  it('网页会话：标签显示「网页访客」，placeholder 与按钮只说记入会话', async () => {
    const web = conversationOf('web')
    const html = await renderView({ conversations: [web], selectedConversation: web })

    // 卡片与详情头都不再原样打印 `web`。
    expect(html).toContain('网页访客')
    expect(html).toMatch(/class="conversation-channel"[^>]*>网页访客<\/span>/)
    expect(html).toContain('回复会记入这条网页会话…')
    expect(html).toContain('记入会话')
    // 不得替网页会话承诺飞书投递。
    expect(html).not.toContain('回复会直接发到飞书…')
    expect(html).not.toContain('发送到飞书')
  })

  it('飞书会话：仍显示「飞书」、直接发到飞书与「发送到飞书」', async () => {
    const feishu = conversationOf('feishu')
    const html = await renderView({ conversations: [feishu], selectedConversation: feishu })

    expect(html).toContain('飞书')
    expect(html).toMatch(/class="conversation-channel"[^>]*>飞书<\/span>/)
    expect(html).toContain('回复会直接发到飞书…')
    expect(html).toContain('发送到飞书')
    expect(html).not.toContain('回复会记入这条网页会话…')
  })

  it('未知渠道：标签回落原值，回复控件用通用措辞', async () => {
    const other = conversationOf('wechat')
    const html = await renderView({ conversations: [other], selectedConversation: other })

    expect(html).toContain('wechat')
    expect(html).toContain('回复会记入这条会话…')
    expect(html).toContain('记入会话')
    expect(html).not.toContain('发送到飞书')
  })

  it('空态与提示同时覆盖飞书与网页访客', async () => {
    const html = await renderView({ conversations: [], selectedConversation: null })

    expect(html).toContain('飞书或网页访客来消息后会出现在这里。')
    expect(html).toContain('飞书与网页访客的会话都归集在这里。')
    expect(html).not.toContain('收件箱')
  })
})

describe('渠道会话关联真实工单与订单（item 262 P1-1 / P1-2）', () => {
  it('消息里的工单号命中现存工单时渲染关联工单卡与已落工单', async () => {
    const linked = conversationOf('web', {
      messages: [
        { role: 'user', text: '订单 90001 的退款为什么还没到账？', at: '2026-12-01T10:00:00Z' },
        { role: 'assistant', text: '已转人工跟进。（工单号 T1798022066303-e）', at: '2026-12-01T10:00:01Z' },
      ],
    })
    const html = await renderView({
      conversations: [linked],
      selectedConversation: linked,
      tickets: [ticketOf()],
    })

    expect(html).toContain('class="linked-ticket"')
    expect(html).toContain('关联工单')
    expect(html).toContain('降级转人工 · 等待处理')
    expect(html).toContain('查看工单 →')
    expect(html).toContain('已落工单')
    expect(html).toContain('订单 90001 · 转人工队列')
    expect(html).toMatch(/<dt[^>]*>订单<\/dt><dd[^>]*>90001<\/dd>/)
    expect(html).toMatch(/<dt[^>]*>去向<\/dt><dd[^>]*>转人工队列<\/dd>/)
    // customerId 不是订单号，不得出现在订单列或标题里。
    expect(html).not.toMatch(/<dt[^>]*>订单<\/dt><dd[^>]*>C001<\/dd>/)
  })

  it('消息里的工单号不在工单列表时，不伪造关联工单', async () => {
    const orphan = conversationOf('web', {
      messages: [
        { role: 'user', text: '订单 90002 的退款为什么还没到账？', at: '2026-12-01T10:00:00Z' },
        { role: 'assistant', text: '已转人工。（工单号 T1790000000000-a）', at: '2026-12-01T10:00:01Z' },
      ],
      status: 'AGENT',
    })
    const html = await renderView({
      conversations: [orphan],
      selectedConversation: orphan,
      tickets: [ticketOf()],
    })

    expect(html).not.toContain('class="linked-ticket"')
    // 页面副标题本身含「需人工的已落工单」；这里断言的是状态 chip 不再标成已落工单。
    expect(html).not.toMatch(/status-pill[^>]*>已落工单<\/span>/)
    expect(html).toContain('已回复')
    expect(html).toContain('订单 90002 · 坐席接管处理中')
    expect(html).toMatch(/<dt[^>]*>去向<\/dt><dd[^>]*>坐席接管处理中<\/dd>/)
  })

  it('没有订单号与记忆槽位时显示暂无订单，去向按会话状态计算', async () => {
    const bot = conversationOf('web', {
      status: 'BOT',
      lastMessage: '生鲜坏果怎么理赔？',
      messages: [{ role: 'user', text: '生鲜坏果怎么理赔？', at: '2026-12-01T10:00:00Z' }],
    })
    const html = await renderView({ conversations: [bot], selectedConversation: bot })

    expect(html).toContain('暂无订单')
    expect(html).toContain('智能助手自动应答')
    expect(html).not.toContain('C001')
    expect(html).not.toContain('>转人工队列<')
  })
})

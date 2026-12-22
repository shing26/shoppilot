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
import type { ChannelConversation, ConversationMemory } from '../api'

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
  memory?: ConversationMemory | null
}): Promise<string> {
  return renderToString(createSSRApp(ConversationsView, {
    conversations: options.conversations,
    selectedConversation: options.selectedConversation,
    selectedConversationId: options.selectedConversation?.conversationId ?? '',
    conversationLoading: false,
    notificationsEnabled: true,
    soundEnabled: true,
    conversationInFlight: '',
    memory: options.memory ?? null,
    memoryLoading: false,
    memoryError: '',
    memoryNote: '',
    memoryDeleting: false,
    reply: '',
  }))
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
    expect(html).toContain('飞书与网页访客的会话都在这个收件箱。')
  })

  it('坐席可见摘要与结构化槽位，并标明业务查询优先于买家自述', async () => {
    const web = conversationOf('web')
    const memory: ConversationMemory = {
      conversationId: web.conversationId,
      summary: '买家咨询订单 90001 的退款，已说明需要人工审批。',
      slots: {
        orderNo: { value: '90001', source: 'business_query', trusted: true },
        address: { value: '某省某市演示地址', source: 'buyer', trusted: false },
      },
      status: 'ACTIVE',
      deleted: false,
      updatedAt: '2026-12-22T02:00:00Z',
    }
    const html = await renderView({ conversations: [web], selectedConversation: web, memory })

    expect(html).toContain('会话记忆')
    expect(html).toContain('仅坐席可见；业务查询结果优先于买家自述与摘要。')
    expect(html).toContain('买家咨询订单 90001 的退款')
    expect(html).toContain('订单号')
    expect(html).toContain('90001')
    expect(html).toContain('业务查询')
    expect(html).toContain('买家自述')
    expect(html).toContain('删除摘要')
  })

  it('摘要已删除时显示可继续状态，不再提供删除旧摘要的入口', async () => {
    const web = conversationOf('web')
    const memory: ConversationMemory = {
      conversationId: web.conversationId,
      summary: '',
      slots: {},
      status: 'DELETED',
      deleted: true,
      updatedAt: '2026-12-22T02:00:00Z',
    }
    const html = await renderView({ conversations: [web], selectedConversation: web, memory })

    expect(html).toContain('摘要与槽位已删除；会话可继续')
    expect(html).not.toContain('确认删除')
  })
})

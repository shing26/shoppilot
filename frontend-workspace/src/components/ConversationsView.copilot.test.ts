/**
 * AC-COPILOT-1 坐席推荐草稿面板 SSR 回归：草稿只读展示、引用出处、降级文案与「不采用」入口。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import ConversationsView from './ConversationsView.vue'
import type { ChannelConversation, CopilotSuggestion } from '../api'

function conversationOf(): ChannelConversation {
  return {
    conversationId: 'web:c-1',
    channel: 'web',
    tenantId: 'T001',
    customerId: 'C001',
    status: 'AGENT',
    assignee: '坐席甲',
    unread: 0,
    messages: [
      { role: 'user', text: '订单 90001 什么状态', at: '2026-12-24T00:00:00Z' },
    ],
    lastMessage: '订单 90001 什么状态',
    lastAt: '2026-12-24T00:00:00Z',
    handoffTicketId: null,
  }
}

async function renderView(copilot: CopilotSuggestion | null): Promise<string> {
  const web = conversationOf()
  return renderToString(createSSRApp(ConversationsView, {
    conversations: [web],
    selectedConversation: web,
    selectedConversationId: web.conversationId,
    conversationLoading: false,
    notificationsEnabled: true,
    soundEnabled: true,
    conversationInFlight: '',
    memory: null,
    memoryLoading: false,
    memoryError: '',
    memoryNote: '',
    memoryDeleting: false,
    copilot,
    copilotNote: '',
    reply: copilot?.draft ?? '',
  }))
}

describe('坐席推荐草稿面板（AC-COPILOT-1）', () => {
  it('展示会话摘要、政策与订单事实引用出处，并提供不采用入口', async () => {
    const html = await renderView({
      summary: '买家咨询订单 90001 状态',
      slots: {
        orderNo: { value: '90001', source: 'business_query', trusted: true },
      },
      draft: '您好，订单 90001 当前运输中',
      draftId: 'draft-1',
      citations: [
        {
          kind: 'POLICY', ruleId: 'R-ORDER-1', heading: '售后政策 > 订单状态',
          doc: 'policy.md', orderNo: '', field: '', value: '', source: 'HybridRetriever',
        },
        {
          kind: 'ORDER_FACT', ruleId: '', heading: '', doc: '',
          orderNo: '90001', field: 'status', value: 'SHIPPED', source: 'queryOrderDetail',
        },
      ],
      degraded: false,
      degradedReason: '',
    })

    expect(html).toContain('坐席推荐草稿')
    expect(html).toContain('买家咨询订单 90001 状态')
    expect(html).toContain('订单号')
    expect(html).toContain('90001')
    expect(html).toContain('业务查询')
    expect(html).toContain('R-ORDER-1')
    expect(html).toContain('policy.md')
    expect(html).toContain('订单 90001 · status=SHIPPED · queryOrderDetail')
    expect(html).toContain('不采用草稿')
    expect(html).toContain('系统不会自动发送')
    expect(html).toContain('您好，订单 90001 当前运输中')
  })

  it('降级时明确暂无推荐/建议，不展示引用与不采用入口', async () => {
    const html = await renderView({
      summary: '',
      slots: {},
      draft: '',
      draftId: '',
      citations: [],
      degraded: true,
      degradedReason: 'COPILOT_TIMEOUT',
    })

    expect(html).toContain('暂无推荐/建议')
    expect(html).toContain('COPILOT_TIMEOUT')
    expect(html).not.toContain('不采用草稿')
    expect(html).not.toContain('草稿已填入编辑框')
  })
})

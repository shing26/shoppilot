/**
 * AC-MEM-1 会话记忆面板的 SSR 渲染回归。
 *
 * <p>沿用 `ConversationsView.test.ts` 的 `renderToString` 先例，不引 jsdom 或测试工具库：
 * 断言坐席可见摘要/槽位、来源标注，以及删除后不再提供删除入口。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import ConversationsView from './ConversationsView.vue'
import type { ChannelConversation, ConversationMemory } from '../api'

function conversationOf(channel: string): ChannelConversation {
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
  }
}

async function renderView(memory: ConversationMemory | null): Promise<string> {
  const web = conversationOf('web')
  return renderToString(createSSRApp(ConversationsView, {
    conversations: [web],
    selectedConversation: web,
    selectedConversationId: web.conversationId,
    conversationLoading: false,
    notificationsEnabled: true,
    soundEnabled: true,
    conversationInFlight: '',
    memory,
    memoryLoading: false,
    memoryError: '',
    memoryNote: '',
    memoryDeleting: false,
    reply: '',
  }))
}

describe('会话记忆面板（AC-MEM-1）', () => {
  it('坐席可见摘要与结构化槽位，并标明业务查询优先于买家自述', async () => {
    const html = await renderView({
      conversationId: 'web:c-1',
      summary: '买家咨询订单 90001 的退款，已说明需要人工审批。',
      slots: {
        orderNo: { value: '90001', source: 'business_query', trusted: true },
        address: { value: '某省某市演示地址', source: 'buyer', trusted: false },
      },
      status: 'ACTIVE',
      deleted: false,
      updatedAt: '2026-12-22T02:00:00Z',
    })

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
    const html = await renderView({
      conversationId: 'web:c-1',
      summary: '',
      slots: {},
      status: 'DELETED',
      deleted: true,
      updatedAt: '2026-12-22T02:00:00Z',
    })

    expect(html).toContain('摘要与槽位已删除；会话可继续')
    expect(html).not.toContain('确认删除')
  })
})

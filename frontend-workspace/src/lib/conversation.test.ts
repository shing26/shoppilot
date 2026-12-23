import { describe, expect, it } from 'vitest'
import type { ChannelConversation, ConversationMemory } from '../api'
import type { Ticket } from '../types'
import {
  NO_ORDER_TEXT,
  conversationDestination,
  conversationHeadline,
  conversationStatusText,
  conversationTraceNote,
  extractOrderNo,
  linkedTicketSummary,
  resolveLinkedTicket,
  ticketIdsInConversation,
} from './conversation'

function conversation(overrides: Partial<ChannelConversation> = {}): ChannelConversation {
  return {
    conversationId: 'web:c-1',
    channel: 'web',
    tenantId: 'T001',
    customerId: 'C001',
    status: 'BOT',
    assignee: null,
    unread: 0,
    messages: [],
    lastMessage: '',
    lastAt: '2026-12-01T10:00:00Z',
    handoffTicketId: null,
    ...overrides,
  }
}

function ticket(overrides: Partial<Ticket> = {}): Ticket {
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

describe('渠道会话关联真实工单', () => {
  it('消息里出现且存在于工单列表的工单号会被关联', () => {
    const row = conversation({
      messages: [
        { role: 'user', text: '订单 90001 的退款为什么还没到账？', at: '2026-12-01T10:00:00Z' },
        { role: 'assistant', text: '已转人工跟进。（工单号 T1798022066303-e）', at: '2026-12-01T10:00:01Z' },
      ],
    })
    const tickets = [ticket()]

    expect(ticketIdsInConversation(row)).toContain('T1798022066303-e')
    expect(resolveLinkedTicket(row, tickets)?.id).toBe('T1798022066303-e')
  })

  it('显式 handoffTicketId 且工单存在时优先使用；工单不在列表里不伪造', () => {
    const tickets = [ticket()]
    expect(resolveLinkedTicket(conversation({ handoffTicketId: 'T1798022066303-e' }), tickets)?.id)
      .toBe('T1798022066303-e')

    const ghost = conversation({
      handoffTicketId: 'T1799999999999-z',
      messages: [{ role: 'assistant', text: '（工单号 T1799999999999-z）', at: '2026-12-01T10:00:01Z' }],
    })
    expect(resolveLinkedTicket(ghost, tickets)).toBeNull()
  })

  it('消息里有工单号但工单列表没有时，不产生关联', () => {
    const row = conversation({
      messages: [{ role: 'assistant', text: '已转人工。（工单号 T1790000000000-a）', at: '2026-12-01T10:00:01Z' }],
    })
    expect(resolveLinkedTicket(row, [ticket()])).toBeNull()
  })
})

describe('订单号与去向（P1-2）', () => {
  it('订单号来自消息里的真实订单，不把 customerId 当订单', () => {
    const row = conversation({
      messages: [{ role: 'user', text: '订单 90001 的退款进度怎么查？', at: '2026-12-01T10:00:00Z' }],
    })
    expect(extractOrderNo(row)).toBe('90001')
    expect(extractOrderNo(row)).not.toBe('C001')
  })

  it('消息没有订单号时回落到会话记忆槽位，再没有则为「暂无订单」', () => {
    const memory = {
      conversationId: 'web:c-1',
      summary: '',
      slots: { orderNo: { value: '90002', source: 'business_query', trusted: true } },
      status: 'ACTIVE',
      deleted: false,
      updatedAt: null,
    } as ConversationMemory

    expect(extractOrderNo(conversation(), memory)).toBe('90002')
    expect(extractOrderNo(conversation(), null)).toBe(NO_ORDER_TEXT)
    expect(extractOrderNo(conversation(), null)).not.toBe('C001')
  })

  it('去向按会话状态与关联工单计算，不再硬编码转人工队列', () => {
    const linked = ticket()
    expect(conversationDestination(conversation({ status: 'BOT' }), linked)).toBe('转人工队列')
    expect(conversationDestination(conversation({ status: 'AGENT' }), null)).toBe('坐席接管处理中')
    expect(conversationDestination(conversation({ status: 'BOT' }), null)).toBe('智能助手自动应答')
  })

  it('状态 chip、列表说明与详情标题都与真实关联一致', () => {
    const linked = ticket()
    expect(conversationStatusText(linked)).toBe('已落工单')
    expect(conversationStatusText(null)).toBe('已回复')
    expect(conversationTraceNote(conversation(), linked)).toContain('已转人工 · 工单 T…')
    expect(conversationTraceNote(conversation({ status: 'AGENT' }), null)).toBe('客服已回复')
    expect(conversationTraceNote(conversation({ status: 'BOT' }), null)).toBe('智能助手已引用政策条款回复')

    const row = conversation({
      messages: [{ role: 'user', text: '订单 90001 的退款为什么还没到账？', at: '2026-12-01T10:00:00Z' }],
    })
    expect(conversationHeadline(row, linked)).toBe('订单 90001 · 转人工队列')
    expect(conversationHeadline(conversation({ status: 'BOT' }), null)).toBe('暂无订单 · 智能助手自动应答')
  })

  it('关联工单摘要使用来源与状态的可读名', () => {
    expect(linkedTicketSummary(ticket())).toBe('降级转人工 · 等待处理')
    expect(linkedTicketSummary(ticket({ source: 'REFUND_APPROVAL', status: 'ASSIGNED' })))
      .toBe('退款审批 · 处理中')
  })
})

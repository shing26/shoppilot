/**
 * 渠道会话与真实数据的纯前端关联（item 262 P1-1 / P1-2）。
 *
 * <p>会话读口没有 `orderNo`，且当前后端的 `handoffTicketId` 恒为 `null`；但会话消息里
 * 会带上真实工单号（如「（工单号 T...）」）与订单号。这里只把**消息里出现且确实存在于
 * 工单列表**的工单关联出来——不在列表里的工单号不伪造工单卡，也不改后端契约。
 */
import type { ChannelConversation, ConversationMemory } from '../api'
import type { Ticket } from '../types'
import { SOURCE_LABEL, STATUS_LABEL } from '../types'
import { shortTicketId } from './format'

const TICKET_ID_RE = /\bT\d{6,}-[A-Za-z0-9]+\b/g
const ORDER_NO_RE = /(?:订单号?|单号)\s*[：:#]?\s*(\d{5,}|ORD-\d{8}-\d{4})/g
const BARE_ORDER_RE = /\b(ORD-\d{8}-\d{4})\b/g

export const NO_ORDER_TEXT = '暂无订单'

function messageTexts(conversation: ChannelConversation): string[] {
  const texts = (conversation.messages ?? [])
    .map((message) => message.text ?? '')
    .filter((text) => text.trim() !== '')
  const last = conversation.lastMessage?.trim() ?? ''
  if (last && !texts.includes(last)) texts.push(last)
  return texts
}

/** 会话里出现过的工单号（最新消息优先），加上显式 `handoffTicketId`（若有）。 */
export function ticketIdsInConversation(conversation: ChannelConversation): string[] {
  const ids = new Set<string>()
  const texts = messageTexts(conversation)
  for (let index = texts.length - 1; index >= 0; index -= 1) {
    for (const match of texts[index].matchAll(TICKET_ID_RE)) ids.add(match[0])
  }
  if (conversation.handoffTicketId) ids.add(conversation.handoffTicketId)
  return [...ids]
}

/**
 * 解析会话的关联工单：优先 `handoffTicketId`，其次消息里出现且仍在工单列表里的真实工单。
 * 找不到返回 `null`——没有真实工单就不画关联工单卡。
 */
export function resolveLinkedTicket(
  conversation: ChannelConversation | null | undefined,
  tickets: readonly Ticket[],
): Ticket | null {
  if (!conversation) return null
  if (conversation.handoffTicketId) {
    const direct = tickets.find((ticket) => ticket.id === conversation.handoffTicketId)
    if (direct) return direct
  }
  for (const id of ticketIdsInConversation(conversation)) {
    const found = tickets.find((ticket) => ticket.id === id)
    if (found) return found
  }
  return null
}

/**
 * 从会话消息提取真实订单号，找不到再看会话记忆的 `orderNo` 槽位。
 * 绝不把 `customerId`（如 C001）当订单号显示；都没有时如实写「暂无订单」。
 */
export function extractOrderNo(
  conversation: ChannelConversation | null | undefined,
  memory?: ConversationMemory | null,
): string {
  if (conversation) {
    const texts = messageTexts(conversation)
    for (let index = texts.length - 1; index >= 0; index -= 1) {
      const text = texts[index]
      for (const match of text.matchAll(ORDER_NO_RE)) {
        const value = match[1]?.trim()
        if (value) return value
      }
      for (const match of text.matchAll(BARE_ORDER_RE)) {
        const value = match[1]?.trim()
        if (value) return value
      }
    }
  }
  const slot = memory?.slots?.orderNo?.value?.trim()
  return slot || NO_ORDER_TEXT
}

/** 去向按真实会话状态计算，不再硬编码「转人工队列」。 */
export function conversationDestination(
  conversation: ChannelConversation,
  linkedTicket: Ticket | null,
): string {
  if (linkedTicket) return '转人工队列'
  if (conversation.status === 'AGENT') return '坐席接管处理中'
  if (conversation.status === 'BOT') return '智能助手自动应答'
  return conversation.status ? `状态 ${conversation.status}` : '—'
}

/** 详情大标题：订单号（或暂无订单）· 去向。 */
export function conversationHeadline(
  conversation: ChannelConversation,
  linkedTicket: Ticket | null,
  memory?: ConversationMemory | null,
): string {
  const order = extractOrderNo(conversation, memory)
  const orderLabel = order === NO_ORDER_TEXT ? order : `订单 ${order}`
  return `${orderLabel} · ${conversationDestination(conversation, linkedTicket)}`
}

/** 契约 5-1/5-3 的状态 chip：已落工单 / 已回复。 */
export function conversationStatusText(linkedTicket: Ticket | null): string {
  return linkedTicket ? '已落工单' : '已回复'
}

/** 会话列表行的去向说明。 */
export function conversationTraceNote(
  conversation: ChannelConversation,
  linkedTicket: Ticket | null,
): string {
  if (linkedTicket) return `已转人工 · 工单 ${shortTicketId(linkedTicket.id)}`
  if (conversation.status === 'AGENT') return '客服已回复'
  return '智能助手已引用政策条款回复'
}

/** 关联工单卡的「类型 · 状态」一行。 */
export function linkedTicketSummary(ticket: Ticket): string {
  const type = ticket.source ? (SOURCE_LABEL[ticket.source] ?? ticket.source) : '工单'
  const status = STATUS_LABEL[ticket.status] ?? ticket.status
  return `${type} · ${status}`
}

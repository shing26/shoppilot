/**
 * 渠道文案（B9-A，审计 #6）：飞书 / 网页访客 / 未知渠道三种取值。
 *
 * <p>覆盖 AC9–AC11：标签、placeholder、按钮、成功回执都不能在网页会话上冒充飞书投递。
 */
import { describe, expect, it } from 'vitest'
import {
  CHANNEL_EMPTY,
  CHANNEL_INBOX_HINT,
  channelLabel,
  handoffNote,
  replyActionLabel,
  replyNote,
  replyPlaceholder,
} from './channel'

describe('channelLabel', () => {
  it('feishu → 飞书，web → 网页访客', () => {
    expect(channelLabel('feishu')).toBe('飞书')
    expect(channelLabel('web')).toBe('网页访客')
  })

  it('未知渠道回落原值，不硬套一个中文名', () => {
    expect(channelLabel('wechat')).toBe('wechat')
  })
})

describe('replyPlaceholder / replyActionLabel', () => {
  it('飞书承诺直接发到飞书', () => {
    expect(replyPlaceholder('feishu')).toBe('回复会直接发到飞书…')
    expect(replyActionLabel('feishu')).toBe('发送到飞书')
  })

  it('网页会话只说记入这条会话，不承诺送达', () => {
    expect(replyPlaceholder('web')).toBe('回复会记入这条网页会话…')
    expect(replyActionLabel('web')).toBe('记入会话')
  })

  it('未知渠道用通用措辞，不冒充飞书', () => {
    expect(replyPlaceholder('wechat')).toBe('回复会记入这条会话…')
    expect(replyActionLabel('wechat')).toBe('记入会话')
  })
})

describe('replyNote', () => {
  it('飞书回执仍是「已发送到飞书」', () => {
    expect(replyNote('feishu')).toBe('已发送到飞书')
  })

  it('网页会话不得声称发到飞书，须说明只记入会话、访客暂不会实时收到', () => {
    const note = replyNote('web')
    expect(note).not.toContain('飞书')
    expect(note).toContain('已记入会话')
    expect(note).toContain('暂时不会实时收到')
  })

  it('未知渠道同样不声称已送达', () => {
    const note = replyNote('wechat')
    expect(note).toContain('已记入会话')
    expect(note).toContain('暂时不会实时收到')
  })
})

describe('渠道会话提示与空态', () => {
  it('提示同时覆盖飞书与网页访客，且写明网页回复只记入会话', () => {
    expect(CHANNEL_INBOX_HINT).toContain('飞书')
    expect(CHANNEL_INBOX_HINT).toContain('网页访客')
    expect(CHANNEL_INBOX_HINT).toContain('只记入会话')
    expect(CHANNEL_INBOX_HINT).not.toContain('收件箱')
  })

  it('空态同时覆盖两种来源，不再只写飞书', () => {
    expect(CHANNEL_EMPTY).toContain('飞书')
    expect(CHANNEL_EMPTY).toContain('网页访客')
  })
})

describe('handoffNote（B10-A：接管/释放回执如实反映通知是否送达）', () => {
  it('feishu 接管且通知已送达 → 仍是「已接管会话」', () => {
    expect(handoffNote('feishu', 'takeover', true)).toBe('已接管会话')
  })

  it('feishu 接管且通知未送达 → 同时说明已接管与未收到', () => {
    const note = handoffNote('feishu', 'takeover', false)
    expect(note).toContain('已接管')
    expect(note).toContain('未收到')
  })

  it('feishu 释放且通知已送达 → 仍是「已释放回智能助手」', () => {
    expect(handoffNote('feishu', 'release', true)).toBe('已释放回智能助手')
  })

  it('feishu 释放且通知未送达 → 同时说明已释放与未收到', () => {
    const note = handoffNote('feishu', 'release', false)
    expect(note).toContain('已释放')
    expect(note).toContain('未收到')
  })

  it('feishu 旧响应没有 noticeSent → 与现状逐字一致', () => {
    expect(handoffNote('feishu', 'takeover', undefined)).toBe('已接管会话')
    expect(handoffNote('feishu', 'release', undefined)).toBe('已释放回智能助手')
  })

  it('web 渠道即便 noticeSent:false 也不警告（本就不推送）', () => {
    expect(handoffNote('web', 'takeover', false)).toBe('已接管会话')
    expect(handoffNote('web', 'release', false)).toBe('已释放回智能助手')
  })

  it('未知渠道同样不出现「未收到」', () => {
    expect(handoffNote('wechat', 'takeover', false)).toBe('已接管会话')
    expect(handoffNote('wechat', 'release', false)).toBe('已释放回智能助手')
  })
})

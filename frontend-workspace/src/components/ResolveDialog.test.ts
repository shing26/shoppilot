/**
 * 结单示例文案（B13 AC1）。
 *
 * <p>结单意见会随结果回流给买家，示例里写「3 个工作日到账」等于让坐席替支付渠道承诺
 * 出款时效。这里用 SSR 输出钉住 placeholder 的新口径，并确认对话框语义没有回退。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import ResolveDialog from './ResolveDialog.vue'
import type { Ticket } from '../types'

const target: Ticket = {
  id: 'T1700000000000-1',
  tenantId: 'T001',
  customerId: 'C001',
  reason: 'REFUND',
  userQuery: '申请退款，订单一直没发货',
  status: 'ASSIGNED',
  priority: 'normal',
  createdAt: '2026-09-01T10:00:00Z',
  source: 'DEGRADE',
  queue: 'DEFAULT',
  assignee: 'agent',
  slaDeadline: null,
  escalatedAt: null,
  transcript: '',
  payload: null,
}

function render(): Promise<string> {
  return renderToString(createSSRApp(ResolveDialog, {
    note: '',
    target,
    error: '',
    inFlight: '',
  }))
}

describe('结单对话框（B13）', () => {
  it('示例不再承诺到账时效', async () => {
    const html = await render()

    expect(html).toContain('到账时间以支付渠道为准')
    expect(html).not.toContain('3 个工作日')
    expect(html).not.toContain('3个工作日')
    // 标题与结单后的责任说明保持原样。
    expect(html).toContain('处理完成')
    expect(html).toContain('结单后不能再流转')
  })

  it('对话框语义三件套仍在', async () => {
    const html = await render()

    expect(html).toContain('role="dialog"')
    expect(html).toContain('aria-modal="true"')
    expect(html).toContain('aria-labelledby="resolve-title"')
    expect(html).toContain('id="resolve-title"')
  })
})

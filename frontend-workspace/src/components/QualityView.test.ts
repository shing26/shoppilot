import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import QualityView from './QualityView.vue'
import type { QualityReport } from '../api'

const REPORT: QualityReport = {
  generatedAt: '2026-12-23T10:00:00Z',
  scope: 'process-local-cumulative',
  requests: { total: 128, fallbacks: 9, fallbackRatio: 0.07 },
  handoff: {
    rows: [],
    allowed: 41,
    blocked: 6,
    blockedRatio: 0.128,
    blockedByReason: { MONEY: 3 },
    decisionSeconds: { count: 41, meanSeconds: 0.038, maxSeconds: 0.412 },
  },
  toolRisk: {
    rows: [
      { tool: 'APPLY_REFUND', risk: 'MONEY_WRITE', hitl: 'true', role: 'AFTER_SALES', count: 5 },
      { tool: 'QUERY_ORDER_DETAIL', risk: 'READ_ONLY', hitl: 'false', role: 'AFTER_SALES', count: 86 },
      { tool: 'MODIFY_DELIVERY_ADDRESS', risk: 'LOW_RISK_WRITE', hitl: 'true', role: 'PRE_SALES', count: 4 },
      { tool: 'HARD_DELETE', risk: 'IRREVERSIBLE_WRITE', hitl: 'true', role: 'SYSTEM', count: 1 },
    ],
  },
  friction: {
    toolSuccessFallbacks: 0,
    repeatedSlotAsks: 1,
    repeatedSlotAsksByPhase: [],
    handoffContextLosses: [],
  },
  audit: { available: true, windowMinutes: 15, actions: { TICKET_CLAIMED: 2 } },
}

function render(): Promise<string> {
  return renderToString(createSSRApp(QualityView, {
    quality: REPORT,
    qualityLoading: false,
    blockedReasonEntries: [['MONEY', 3]],
    auditActionEntries: [['TICKET_CLAIMED', 2]],
    handoffContextLossCount: 0,
  }))
}

describe('编排质量工具风险面（item 262 P1-5）', () => {
  it('风险显示低 / 中 / 高 chip，角色显示人类可读名，不直出内部枚举', async () => {
    const html = await render()

    expect(html).toContain('退款申请')
    expect(html).toContain('订单查询')
    expect(html).toContain('修改收货地址')
    expect(html).toContain('坐席')
    expect(html).toContain('售前')
    expect(html).toContain('系统')
    expect(html).toMatch(/risk-chip[^>]*>高</)
    expect(html).toMatch(/risk-chip[^>]*>低</)
    expect(html).toMatch(/risk-chip[^>]*>中</)

    // 内部枚举不得直出给坐席。
    for (const raw of [
      'MONEY_WRITE', 'READ_ONLY', 'LOW_RISK_WRITE', 'IRREVERSIBLE_WRITE',
      'AFTER_SALES', 'PRE_SALES', 'APPLY_REFUND', 'QUERY_ORDER_DETAIL', 'MODIFY_DELIVERY_ADDRESS', 'HARD_DELETE',
    ]) {
      expect(html).not.toContain(raw)
    }
  })
})

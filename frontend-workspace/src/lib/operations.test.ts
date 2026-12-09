import { describe, expect, it } from 'vitest'
import {
  actorText,
  auditActionLabel,
  auditCompletenessText,
  funnelShare,
  guardBlocksCaption,
  latencyText,
} from './operations'

describe('operations view helpers', () => {
  it('拦截数只按契约文案标注进程内语义', () => {
    expect(guardBlocksCaption('process_local_day')).toBe('今日（进程内，重启清零）')
    expect(guardBlocksCaption('persistent')).toBe('今日（口径未标注）')
    expect(guardBlocksCaption(undefined)).toBe('今日（口径未标注）')
  })

  it('审批时延无样本不显示 0 秒', () => {
    expect(latencyText(null)).toBe('暂无样本')
    expect(latencyText(undefined)).toBe('暂无样本')
    expect(latencyText(-1)).toBe('暂无样本')
    expect(latencyText(0)).toBe('0.0 秒')
    expect(latencyText(12.34)).toBe('12.3 秒')
    expect(latencyText(65)).toBe('1 分 5 秒')
    expect(latencyText(3600)).toBe('1 小时 0 分')
  })

  it('漏斗占比分母为 0 时显示破折号', () => {
    expect(funnelShare(2, 8)).toBe('25.0%')
    expect(funnelShare(0, 0)).toBe('—')
    expect(funnelShare(1, 0)).toBe('—')
  })

  it('审计动作与操作者标签不吞未知值', () => {
    expect(auditActionLabel('REFUND_APPROVED')).toBe('放行')
    expect(auditActionLabel('REFUND_REJECTED')).toBe('驳回')
    expect(auditActionLabel('REFUND_OTHER')).toBe('REFUND_OTHER')
    expect(actorText('admin', true)).toBe('admin')
    expect(actorText('admin', false)).toBe('admin（未验签）')
    expect(actorText('', true)).toBe('—')
  })

  it('审计完整性摘要用已审核条数作分母', () => {
    expect(auditCompletenessText(0, 0, 0)).toBe('暂无已审核样本')
    expect(auditCompletenessText(8, 8, 0)).toBe('8/8 条有且仅有一条已验签审计')
    expect(auditCompletenessText(8, 6, 2)).toBe('6/8 条完整，缺 2 条')
  })
})

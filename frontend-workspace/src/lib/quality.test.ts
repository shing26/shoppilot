import { describe, expect, it } from 'vitest'
import { riskLabel, riskText, riskTone, roleText, toolLabel } from './quality'

describe('工具风险面标签（P1-5）', () => {
  it('后端 ToolRiskTier 映射为契约的低 / 中 / 高', () => {
    expect(riskText('READ_ONLY')).toBe('低')
    expect(riskText('LOW_RISK_WRITE')).toBe('中')
    expect(riskText('MONEY_WRITE')).toBe('高')
    expect(riskText('IRREVERSIBLE_WRITE')).toBe('高')
  })

  it('兼容既有 LOW / MEDIUM / HIGH 取值', () => {
    expect(riskText('LOW')).toBe('低')
    expect(riskText('MEDIUM')).toBe('中')
    expect(riskText('MED')).toBe('中')
    expect(riskText('HIGH')).toBe('高')
  })

  it('tone 与文案同步；未知枚举不直出，回落破折号', () => {
    expect(riskLabel('READ_ONLY')).toEqual({ text: '低', tone: 'low' })
    expect(riskLabel('MONEY_WRITE')).toEqual({ text: '高', tone: 'high' })
    expect(riskText('FUTURE_TIER')).toBe('—')
    expect(riskText('FUTURE_TIER')).not.toBe('FUTURE_TIER')
    expect(riskTone('FUTURE_TIER')).toBe('unknown')
    expect(riskText(null)).toBe('—')
  })
})

describe('工具角色标签（P1-5）', () => {
  it('AFTER_SALES / PRE_SALES 等内部角色映射为人类可读名', () => {
    expect(roleText('AFTER_SALES')).toBe('坐席')
    expect(roleText('PRE_SALES')).toBe('售前')
    expect(roleText('BUYER')).toBe('买家')
    expect(roleText('AGENT')).toBe('坐席')
    expect(roleText('ADMIN')).toBe('管理员')
    expect(roleText('SYSTEM')).toBe('系统')
    expect(roleText('UNROUTED')).toBe('未路由')
  })

  it('未知内部枚举不直出，中文与未知普通文案原样保留', () => {
    expect(roleText('FUTURE_ROLE')).toBe('—')
    expect(roleText('FUTURE_ROLE')).not.toBe('FUTURE_ROLE')
    expect(roleText('巡检')).toBe('巡检')
    expect(roleText('')).toBe('—')
  })
})

describe('工具名标签（P1-5）', () => {
  it('后端工具枚举映射为人类可读名，未知内部枚举回落破折号', () => {
    expect(toolLabel('QUERY_ORDER_DETAIL')).toBe('订单查询')
    expect(toolLabel('QUERY_LOGISTICS')).toBe('物流查询')
    expect(toolLabel('MODIFY_DELIVERY_ADDRESS')).toBe('修改收货地址')
    expect(toolLabel('APPLY_REFUND')).toBe('退款申请')
    expect(toolLabel('CHECK_REFUND_ELIGIBILITY')).toBe('退款资格校验')
    expect(toolLabel('PROPOSE_REFUND')).toBe('退款提案')
    expect(toolLabel('FUTURE_TOOL')).toBe('—')
    expect(toolLabel(null)).toBe('—')
  })
})

/**
 * 编排质量报表的展示映射（item 262 P1-5）。
 *
 * <p>后端 `ToolRiskTier` 是 `READ_ONLY / LOW_RISK_WRITE / MONEY_WRITE / IRREVERSIBLE_WRITE`，
 * `AgentRole` 是 `AFTER_SALES / PRE_SALES` 等内部枚举。页面按契约映射成「低 / 中 / 高」
 * 与人类可读角色，不把内部枚举直出给坐席；未知值不猜，显示 `—`。
 */

export type RiskTone = 'low' | 'medium' | 'high' | 'unknown'

const RISK_LABEL: Record<string, { text: string; tone: RiskTone }> = {
  READ_ONLY: { text: '低', tone: 'low' },
  LOW: { text: '低', tone: 'low' },
  '低': { text: '低', tone: 'low' },
  LOW_RISK_WRITE: { text: '中', tone: 'medium' },
  MEDIUM: { text: '中', tone: 'medium' },
  MED: { text: '中', tone: 'medium' },
  '中': { text: '中', tone: 'medium' },
  MONEY_WRITE: { text: '高', tone: 'high' },
  IRREVERSIBLE_WRITE: { text: '高', tone: 'high' },
  HIGH: { text: '高', tone: 'high' },
  '高': { text: '高', tone: 'high' },
}

const ROLE_LABEL: Record<string, string> = {
  AFTER_SALES: '坐席',
  PRE_SALES: '售前',
  AGENT: '坐席',
  STAFF: '坐席',
  BUYER: '买家',
  CUSTOMER: '买家',
  ADMIN: '管理员',
  SYSTEM: '系统',
  ASSISTANT: '助手',
  UNROUTED: '未路由',
}

const TOOL_LABEL: Record<string, string> = {
  QUERY_ORDER_DETAIL: '订单查询',
  QUERY_LOGISTICS: '物流查询',
  MODIFY_DELIVERY_ADDRESS: '修改收货地址',
  APPLY_REFUND: '退款申请',
  CHECK_REFUND_ELIGIBILITY: '退款资格校验',
  PROPOSE_REFUND: '退款提案',
}

const INTERNAL_ENUM = /^[A-Z][A-Z0-9_]*$/

export function riskLabel(value: unknown): { text: string; tone: RiskTone } {
  const raw = String(value ?? '').trim()
  if (!raw) return { text: '—', tone: 'unknown' }
  return RISK_LABEL[raw] ?? RISK_LABEL[raw.toUpperCase()] ?? { text: '—', tone: 'unknown' }
}

export function riskText(value: unknown): string {
  return riskLabel(value).text
}

export function riskTone(value: unknown): RiskTone {
  return riskLabel(value).tone
}

export function roleText(value: unknown): string {
  const raw = String(value ?? '').trim()
  if (!raw) return '—'
  const mapped = ROLE_LABEL[raw] ?? ROLE_LABEL[raw.toUpperCase()]
  if (mapped) return mapped
  return INTERNAL_ENUM.test(raw) ? '—' : raw
}

export function toolLabel(value: unknown): string {
  const raw = String(value ?? '').trim()
  if (!raw) return '—'
  const mapped = TOOL_LABEL[raw] ?? TOOL_LABEL[raw.toUpperCase()]
  if (mapped) return mapped
  return INTERNAL_ENUM.test(raw) ? '—' : raw
}

import { describe, expect, it } from 'vitest'
import {
  renderMarkdown,
  serverPlanText,
  serverRunDuration,
  serverStateLabel,
} from './format'

describe('renderMarkdown', () => {
  it('把粗体与行内代码渲染成固定标签', () => {
    expect(renderMarkdown('**责任判定**：以 `ruleId` 为准')).toBe(
      '<p><strong>责任判定</strong>：以 <code>ruleId</code> 为准</p>',
    )
  })

  it('先转义 HTML，再插入标签', () => {
    const html = renderMarkdown('<img src=x onerror=alert(1)> **安全**')
    expect(html).not.toContain('<img')
    expect(html).toContain('&lt;img')
    expect(html).toContain('<strong>安全</strong>')
  })

  it('把连续的无序列表收进一个 ul', () => {
    expect(renderMarkdown('- 活鲜：6 小时\n* 冷藏：24 小时')).toBe(
      '<ul><li>活鲜：6 小时</li><li>冷藏：24 小时</li></ul>',
    )
  })

  it('支持单星号斜体', () => {
    expect(renderMarkdown('*超时将无法受理。*')).toBe('<p><em>超时将无法受理。</em></p>')
  })

  it('有序步骤保留原始序号', () => {
    expect(renderMarkdown('1. 核验订单\n2. 提交理赔')).toBe(
      '<ol><li value="1">核验订单</li><li value="2">提交理赔</li></ol>',
    )
  })

  it('空行分段，未闭合的粗体原样保留', () => {
    expect(renderMarkdown('第一段\n\n**还没闭合')).toBe(
      '<p>第一段</p><p>**还没闭合</p>',
    )
  })
})

describe('server run formatting', () => {
  it('状态名翻成买家能读的中文，未知状态原样显示', () => {
    expect(serverStateLabel('TOOL_EXEC')).toBe('调用业务系统')
    expect(serverStateLabel('UNKNOWN_STATE')).toBe('UNKNOWN_STATE')
  })

  it('耗时按轨迹步累加，空轨迹给空串', () => {
    expect(serverRunDuration({ answerId: 'a', trace: [{ state: 'INTAKE', elapsedMillis: 120 },
      { state: 'REPLY', elapsedMillis: 30 }] })).toBe('150ms')
    expect(serverRunDuration({ answerId: 'a', trace: [{ state: 'INTAKE' }] })).toBe('')
  })

  it('plan 文案只拼接工具名、状态与耗时（不含参数）', () => {
    expect(serverPlanText({
      tool: 'queryOrderDetail',
      status: 'OK',
      latencyMillis: 42,
      reflection: true,
    })).toBe('queryOrderDetail · OK · 42ms · 反思重试')
  })
})

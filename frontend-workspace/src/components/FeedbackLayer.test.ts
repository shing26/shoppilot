/**
 * 统一反馈层（S1）的行为单测。
 *
 * <p>成功消退与关闭共用 `createDismissScheduler`：组件把同一个调度器实例绑到
 * 计时器和关闭按钮上，所以这里直接测这条路径；aria 角色再用 SSR 输出核对。
 * 不新增 DOM 测试依赖。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import FeedbackLayer, {
  createDismissScheduler,
  roleOf,
  SUCCESS_DISMISS_MS,
  type FeedbackNotice,
} from './FeedbackLayer.vue'

const success: FeedbackNotice = { id: 'f1', tone: 'success', message: '已放行' }
const error: FeedbackNotice = { id: 'f2', tone: 'error', message: '网关不可达' }

describe('FeedbackLayer', () => {
  beforeEach(() => {
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('成功与错误使用各自的 aria 角色', async () => {
    const html = await renderToString(createSSRApp(FeedbackLayer, { items: [success, error] }))

    expect(html).toContain('role="status"')
    expect(html).toContain('role="alert"')
    expect(html).toContain('aria-label="关闭这条提示"')
    expect(roleOf('success')).toBe('status')
    expect(roleOf('error')).toBe('alert')
  })

  it('成功在 4–6s 内自动消退', () => {
    expect(SUCCESS_DISMISS_MS).toBeGreaterThanOrEqual(4000)
    expect(SUCCESS_DISMISS_MS).toBeLessThanOrEqual(6000)

    const dismissed: string[] = []
    const scheduler = createDismissScheduler((id) => dismissed.push(id))
    scheduler.sync([success])

    vi.advanceTimersByTime(SUCCESS_DISMISS_MS - 1)
    expect(dismissed).toEqual([])

    vi.advanceTimersByTime(1)
    expect(dismissed).toEqual(['f1'])
  })

  it('错误不自动消退', () => {
    const dismissed: string[] = []
    const scheduler = createDismissScheduler((id) => dismissed.push(id))
    scheduler.sync([error])

    vi.advanceTimersByTime(60_000)
    expect(dismissed).toEqual([])
  })

  it('关闭按钮走的 dismiss 立即移除提示', () => {
    const dismissed: string[] = []
    const scheduler = createDismissScheduler((id) => dismissed.push(id))
    scheduler.sync([error])

    scheduler.dismiss('f2')
    expect(dismissed).toEqual(['f2'])

    vi.advanceTimersByTime(60_000)
    expect(dismissed).toEqual(['f2'])
  })

  it('提示被移除后不再触发消退', () => {
    const dismissed: string[] = []
    const scheduler = createDismissScheduler((id) => dismissed.push(id))
    scheduler.sync([success])
    scheduler.sync([])

    vi.advanceTimersByTime(SUCCESS_DISMISS_MS + 1000)
    expect(dismissed).toEqual([])
  })
})

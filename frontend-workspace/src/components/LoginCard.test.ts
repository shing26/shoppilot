import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import LoginCard, { createLoginSubmitGate } from './LoginCard.vue'

const props = {
  tenant: 'T001',
  username: 'agent',
  password: 'secret',
  showLogin: true,
  demoLoading: false,
  loginLoading: false,
  loginError: '',
}

function render(overrides: Partial<typeof props> = {}) {
  return renderToString(createSSRApp(LoginCard, { ...props, ...overrides }))
}

function submitButton(html: string): string {
  return html.match(/<button[^>]*type="submit"[\s\S]*?<\/button>/)?.[0] ?? ''
}

describe('LoginCard', () => {
  it('登录字段有 name 与正确的口令语义', async () => {
    const html = await render()

    expect(html).toContain('name="tenant"')
    expect(html).toContain('name="username"')
    expect(html).toContain('autocomplete="username"')
    expect(html).toContain('name="password"')
    expect(html).toContain('autocomplete="current-password"')
    expect(html).not.toContain('autocomplete="new-password"')
    expect(html).not.toContain('autocomplete="organization"')
  })

  it('登录中禁用提交按钮并显示登录中，不影响演示登录 busy', async () => {
    const html = await render({ loginLoading: true })
    const submit = submitButton(html)

    expect(submit).toContain('disabled')
    expect(submit).toContain('登录中…')
    expect(html.match(/<button class="ghost" type="button" disabled/g)?.length ?? 0).toBe(0)
  })

  it('演示登录 busy 只禁用演示按钮', async () => {
    const html = await render({ demoLoading: true })
    const submit = submitButton(html)

    expect(html.match(/<button class="ghost" type="button" disabled/g)?.length ?? 0).toBe(2)
    expect(submit).not.toContain('disabled')
    expect(submit).toContain('>登录</button>')
  })

  it('错误块带 alert 角色', async () => {
    const html = await render({ loginError: '网关不可达' })
    const error = html.match(/<p[^>]*class="err"[^>]*>/)?.[0] ?? ''

    expect(error).toContain('role="alert"')
    expect(html).toContain('网关不可达')
  })

  it('并发双击只执行一次登录请求', async () => {
    let calls = 0
    let busy = false
    let release!: () => void
    const run = createLoginSubmitGate((next) => {
      busy = next
    })
    const task = async () => {
      calls += 1
      await new Promise<void>((resolve) => {
        release = resolve
      })
    }

    const first = run(task)
    const second = run(task)

    expect(calls).toBe(1)
    expect(busy).toBe(true)
    release()
    await Promise.all([first, second])
    expect(busy).toBe(false)
  })

  it('登录失败后释放 busy，允许再次提交', async () => {
    let busy = false
    let calls = 0
    const run = createLoginSubmitGate((next) => {
      busy = next
    })
    const fail = async () => {
      calls += 1
      throw new Error('boom')
    }

    await expect(run(fail)).rejects.toThrow('boom')
    expect(busy).toBe(false)

    await run(async () => {
      calls += 1
    })
    expect(calls).toBe(2)
    expect(busy).toBe(false)
  })
})

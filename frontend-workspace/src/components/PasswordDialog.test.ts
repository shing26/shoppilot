import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import PasswordDialog from './PasswordDialog.vue'
import source from './PasswordDialog.vue?raw'

const baseStyles = readFileSync(new URL('../styles/base.css', import.meta.url), 'utf8')
const tokens = readFileSync(new URL('../../../frontend-shared/src/tokens.css', import.meta.url), 'utf8')

describe('PasswordDialog', () => {
  it('改密字段有 name 与正确的口令语义', async () => {
    const html = await renderToString(createSSRApp(PasswordDialog, { token: 'token' }))

    expect(html).toContain('name="current-password"')
    expect(html).toContain('autocomplete="current-password"')
    expect(html).toContain('name="new-password"')
    expect(html).toContain('name="confirm-password"')
    expect(html.split('autocomplete="new-password"').length - 1).toBe(2)
  })

  it('错误使用已定义的 rose 令牌，不再引用未定义变量', () => {
    expect(source).not.toContain('--danger-ink')
    expect(source).toMatch(/\.err\s*\{[^}]*color:\s*var\(--rose\)/)
    expect(baseStyles).toMatch(/\.err\s*\{[^}]*color:\s*var\(--rose\)/)
    expect(tokens).toContain('--rose:')
  })
})

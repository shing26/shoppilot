import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import PasswordDialog from './PasswordDialog.vue'
import source from './PasswordDialog.vue?raw'

const baseStyles = readFileSync(new URL('../styles/base.css', import.meta.url), 'utf8')
const tokens = readFileSync(new URL('../../../frontend-shared/src/tokens.css', import.meta.url), 'utf8')

const render = () => renderToString(createSSRApp(PasswordDialog, { token: 'token' }))

describe('PasswordDialog', () => {
  it('复用共享 scrim/dialog 外壳，内容区可接焦点', async () => {
    const html = await render()

    expect(html).toMatch(/<div class="scrim"/)
    expect(html).toMatch(/<form[^>]*class="dialog"/)
    expect(html).toMatch(/<form[^>]*role="dialog"/)
    expect(html).toMatch(/<form[^>]*aria-modal="true"/)
    expect(html).toMatch(/<form[^>]*tabindex="-1"/)
    expect(html).toContain('class="dialog-actions"')
    expect(source).not.toMatch(/\.mask\s*\{/)
    expect(source).not.toMatch(/\.actions\s*\{/)
    expect(source).not.toMatch(/\.dialog\s*\{/)
  })

  it('页级样式提供遮罩、弹窗与按钮容器，遮罩在抽屉之上', () => {
    expect(baseStyles).toMatch(/\.scrim\s*\{[^}]*z-index:\s*60/)
    expect(baseStyles).toMatch(/\.dialog\s*\{/)
    expect(baseStyles).toMatch(/\.dialog-actions\s*\{/)
  })

  it('错误走页级 .err 的 rose 令牌，不再引用未定义变量', () => {
    expect(source).not.toContain('--danger-ink')
    expect(source).not.toMatch(/\.err\s*\{/)
    expect(source).toContain('role="alert"')
    expect(baseStyles).toMatch(/\.err\s*\{[^}]*color:\s*var\(--rose\)/)
    expect(tokens).toContain('--rose:')
  })

  it('接入共享键盘礼让，并在保存中守卫关闭', () => {
    expect(source).toContain('trapDialogFocus')
    expect(source).toMatch(/trapDialogFocus\(panel\.value,\s*requestClose\)/)
    expect(source).toMatch(/function requestClose\(\)\s*\{[^}]*busy\.value/)
    expect(source).toMatch(/<button class="ghost"[^>]*:disabled="busy"[^>]*@click="requestClose"/)
    expect(source).toMatch(/onUnmounted\(\(\) => \{\s*release\?\.\(\)/)
  })
})

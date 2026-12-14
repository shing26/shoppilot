import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import ActivateAccountView from './ActivateAccountView.vue'

describe('ActivateAccountView (B15-SP / D3)', () => {
  it('renders a password field with minimum length and no initial code', async () => {
    const html = await renderToString(createSSRApp(ActivateAccountView))
    expect(html).toContain('type="password"')
    expect(html).toContain('邀请码')
    expect(html).toContain('minlength="8"')
  })
})

import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import StaffView from './StaffView.vue'

const session = { token: 't', username: 'admin', role: 'ADMIN', tenantId: 'T001', customerId: null, capabilities: ['staff' as const] }
const staff = [{ id: 'u1', tenantId: 'T001', username: 'agent1', role: 'AGENT', displayName: '坐席一', active: false, pendingActivation: true }]

function render() {
  return renderToString(createSSRApp(StaffView, { session, staff, loading: false, error: '' }))
}

describe('StaffView (B15-SP / D3)', () => {
  it('renders staff rows and never shows password hashes', async () => {
    const html = await render()
    expect(html).toContain('坐席一')
    expect(html).toContain('待激活')
    expect(html).not.toContain('passwordHash')
  })
  it('has a reissue button for each row', async () => {
    const html = await render()
    expect(html).toContain('重发邀请码')
  })
})

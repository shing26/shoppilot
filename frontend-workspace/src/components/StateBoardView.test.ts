/**
 * 状态板（item 262 契约第 8 页，一板两态）的 SSR 结构核对。
 *
 * <p>只核对渲染结果：板题行、买家登录门、暖墨外壳缩略（三组菜单、运营高亮、
 * capabilities 注记）、真实 403 回执与卡下注记。登录 API 不在 SSR 阶段触发。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import StateBoardView from './StateBoardView.vue'

function render(props: { denial?: { status: number; code: string; message: string } | null; checking?: boolean } = {}) {
  return renderToString(createSSRApp(StateBoardView, {
    denial: props.denial ?? null,
    checking: props.checking ?? false,
  }))
}

describe('StateBoardView（契约 8-1/8-2/8-3/8-4）', () => {
  it('板题行含状态板、两态说明与演示数据 chip', async () => {
    const html = await render({ denial: { status: 403, code: 'role.denied', message: '该功能需要管理员账号' } })

    expect(html).toMatch(/<h1[^>]*>状态板<\/h1>/)
    expect(html).toContain('买家登录门 · 坐席无权拒绝态')
    expect(html).toContain('演示数据')
  })

  it('左半是真实买家登录门：品牌、标题、一键体验、账号/口令表单与可见范围注记', async () => {
    const html = await render()

    expect(html).toContain('买家服务')
    expect(html).toContain('本店客服在线')
    expect(html).toContain('订单、政策与售后')
    expect(html).toContain('在同一条对话里说清楚')
    expect(html).toContain('办理类问题先核验归属')
    expect(html).toContain('一键体验买家')
    expect(html).toContain('演示档可一键进入；正式部署请用买家账号登录。')
    expect(html).toContain('用买家账号登录')
    expect(html).toContain('买家账号')
    expect(html).toContain('口令')
    expect(html).toContain('登录后可查看订单、工单进度与历史对话 · 店铺 T001')
  })

  it('右半外壳缩略含三组菜单、运营高亮与底部 capabilities 注记', async () => {
    const html = await render({ denial: { status: 403, code: 'role.denied', message: '该功能需要管理员账号' } })

    expect(html).toContain('Aftercare · 坐席工作台')
    expect(html).toContain('坐席 · 店铺 T001')
    for (const label of ['工单队列', '渠道会话', '退款审核', '知识飞轮', '编排质量', '渠道连接', '运营', '员工与坐席']) {
      expect(html).toContain(label)
    }
    // 当前「运营」项高亮（active 与 nav-item 同处一个按钮的 class）。
    expect(html).toMatch(/<button[^>]*class="[^"]*active[^"]*nav-item[^"]*"[^>]*>[\s\S]{0,100}?运营/)
    expect(html).toContain('菜单按后端 capabilities 渲染')
  })

  it('右半拒绝卡显示真实 403 回执、边界说明、双按钮与卡下注记', async () => {
    const html = await render({ denial: { status: 403, code: 'role.denied', message: '该功能需要管理员账号' } })

    expect(html).toContain('这个账号不能访问「运营」')
    expect(html).toContain('入口按后端 capabilities 渲染，真正的边界在后端校验。')
    expect(html).toContain('HTTP 403')
    expect(html).toContain('role.denied')
    expect(html).toContain('该功能需要管理员账号')
    expect(html).toContain('返回工单队列')
    expect(html).toContain('换账号')
    expect(html).toContain('买家的 403 与坐席的 403 不是同一句话。')
  })

  it('尚未拿到 403 回执时如实显示实测中，不伪造状态', async () => {
    const html = await render({ checking: true })

    expect(html).toContain('正在向后端实测坐席能力边界…')
    expect(html).not.toContain('HTTP 403')
  })
})

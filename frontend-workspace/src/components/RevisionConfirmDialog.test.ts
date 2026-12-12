/**
 * 修订发布/驳回的二次确认框（B13 AC4）。
 *
 * <p>两种动作都是单向终态：框内必须把「不可撤销」「驳回是终态」「发布即生效」说清楚，
 * 并保留 `ResolveDialog` 同构的对话框语义。用 SSR 输出核对文案与禁用态。
 */
import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import RevisionConfirmDialog from './RevisionConfirmDialog.vue'

interface DialogProps {
  kind: 'publish' | 'reject'
  revisionId: string
  inFlight: boolean
  error: string
}

function render(overrides: Partial<DialogProps> = {}): Promise<string> {
  return renderToString(createSSRApp(RevisionConfirmDialog, {
    kind: 'publish',
    revisionId: 'rev-1',
    inFlight: false,
    error: '',
    ...overrides,
  }))
}

describe('修订二次确认框（B13）', () => {
  it('发布：标题、不可撤销与发布即生效口径、确认文案', async () => {
    const html = await render({ kind: 'publish' })

    expect(html).toContain('发布修订')
    expect(html).toContain('发布后不可撤销')
    expect(html).toContain('写入检索索引并推进纪元')
    expect(html).toContain('失败，可重试')
    expect(html).toContain('确认发布')
    expect(html).toContain('取消')
    expect(html).not.toContain('驳回是终态')
  })

  it('驳回：终态与改稿口径、确认文案', async () => {
    const html = await render({ kind: 'reject' })

    expect(html).toContain('驳回修订')
    expect(html).toContain('驳回是终态')
    expect(html).toContain('这一版不会进语料')
    expect(html).toContain('改稿需另附一稿')
    expect(html).toContain('确认驳回')
    expect(html).toContain('取消')
    expect(html).not.toContain('发布后不可撤销')
  })

  it('对话框语义三件套与修订号', async () => {
    const html = await render({ kind: 'publish', revisionId: 'rev-42' })

    expect(html).toContain('role="dialog"')
    expect(html).toContain('aria-modal="true"')
    expect(html).toContain('aria-labelledby="revision-confirm-title"')
    expect(html).toContain('id="revision-confirm-title"')
    expect(html).toContain('rev-42')
  })

  it('失败信息显示在框内', async () => {
    const html = await render({ error: '现在走不了这一步：状态不允许' })

    expect(html).toContain('现在走不了这一步：状态不允许')
  })

  it('在途时按钮禁用并显示提交中', async () => {
    const html = await render({ inFlight: true })

    expect(html).toContain('提交中…')
    expect(html).not.toContain('确认发布')
    // 取消与确认两个按钮都禁用。
    expect(html.match(/disabled/g)?.length).toBe(2)
  })
})

import { describe, expect, it } from 'vitest'
import { createSSRApp } from 'vue'
import { renderToString } from 'vue/server-renderer'
import KnowledgeUploadPanel from './KnowledgeUploadPanel.vue'
import type {
  KnowledgeUploadBatch,
  KnowledgeUploadSummary,
  KnowledgeUploadTrace,
} from '../api'

const uploads: KnowledgeUploadSummary[] = [
  {
    batchId: 'u-abc-faq.md',
    sourceName: 'faq.md',
    format: 'MD',
    state: 'EFFECTIVE',
    publishState: 'EFFECTIVE',
    publishTargetEpoch: 5,
    publishError: null,
    entryCount: 2,
    createdAt: '2026-12-24T02:00:00Z',
  },
  {
    batchId: 'u-def-base.csv',
    sourceName: 'base.csv',
    format: 'CSV',
    state: 'DRAFT',
    publishState: null,
    publishTargetEpoch: null,
    publishError: null,
    entryCount: 1,
    createdAt: '2026-12-24T03:00:00Z',
  },
]

const detail: KnowledgeUploadBatch = {
  batchId: 'u-abc-faq.md',
  sourceName: 'faq.md',
  format: 'MD',
  state: 'EFFECTIVE',
  publishState: 'EFFECTIVE',
  entryCount: 1,
  chunkCount: 1,
  entries: [
    {
      id: 'KU-1',
      title: '退货上门取件',
      body: '## 上门取件\n签收后七天内可预约上门取件。',
      intent: 'POLICY_RETURN',
      domain: 'ECOMMERCE',
      scope: 'SHOP',
      status: 'PUBLISHED',
      publishState: 'EFFECTIVE',
      publishTargetEpoch: 5,
    },
  ],
  chunks: [
    {
      ruleId: 'rule-return-pickup',
      doc: 'rev-KU-1',
      title: '上门取件',
      headingPath: '退货上门取件 > 上门取件',
      text: '上门取件\n签收后七天内可预约上门取件。',
    },
  ],
}

const trace: KnowledgeUploadTrace = {
  ruleId: 'rule-return-pickup',
  batchId: 'u-abc-faq.md',
  sourceName: 'faq.md',
  entryId: 'KU-1',
  doc: 'rev-KU-1',
  title: '退货上门取件',
  intent: 'POLICY_RETURN',
  domain: 'ECOMMERCE',
  scope: 'SHOP',
  headingPath: '退货上门取件 > 上门取件',
  publishTargetEpoch: 5,
  currentKbEpoch: 6,
}

function baseProps(overrides: Record<string, unknown> = {}) {
  return {
    uploads: [],
    loading: false,
    error: '',
    note: '',
    detail: null,
    detailLoading: false,
    selectedBatchId: '',
    trace: null,
    inFlight: '',
    ...overrides,
  }
}

function render(overrides: Record<string, unknown> = {}) {
  return renderToString(createSSRApp(KnowledgeUploadPanel, baseProps(overrides)))
}

describe('KnowledgeUploadPanel', () => {
  it('提供 Markdown/CSV 文件选择、格式与上限提示，并渲染批次状态和动作', async () => {
    const html = await render({ uploads })

    expect(html).toContain('FAQ 批量导入')
    expect(html).toContain('accept=".md,.markdown,.csv,text/markdown,text/csv"')
    expect(html).toContain('title,body,intent,domain')
    expect(html).toContain('1 MiB / 200 条 / 500 块')
    expect(html).toContain('faq.md')
    expect(html).toContain('已生效')
    expect(html).toContain('发布并生效')
    expect(html).toContain('回滚批次')
    expect(html).toContain('base.csv')
    expect(html).toContain('待发布')
  })

  it('EFFECTIVE 预览展示可引用 ruleId、doc 与回溯入口；回溯结果落到批次/条目/纪元', async () => {
    const html = await render({ uploads, detail, trace, selectedBatchId: detail.batchId })

    expect(html).toContain('退货上门取件 &gt; 上门取件')
    expect(html).toContain('rev-KU-1')
    expect(html).toContain('回溯引用')
    expect(html).toContain('引用回溯')
    expect(html).toContain('发布 5 · 当前 6')
    expect(html).toContain('rule-return-pickup')
  })

  it('已回滚预览不再提供回溯按钮，并显示失败/回滚说明', async () => {
    const rolledBack: KnowledgeUploadSummary = {
      ...uploads[0],
      state: 'ROLLED_BACK',
      publishState: 'ROLLED_BACK',
    }
    const html = await render({
      uploads: [rolledBack],
      detail: { ...detail, state: 'ROLLED_BACK', publishState: 'ROLLED_BACK' },
    })

    expect(html).toContain('已回滚')
    expect(html).toContain('批次发布生效后，这里才能按 ruleId 回溯买家引用的来源。')
    expect(html).not.toContain('回溯引用')
  })

  it('动作在途时禁用上传/发布按钮，并显示明确进度文案', async () => {
    const html = await render({ uploads, inFlight: 'kb:upload-publish:u-def-base.csv' })

    expect(html).toContain('发布中…')
    expect(html).toMatch(/disabled[^>]*>发布中/)
  })
})

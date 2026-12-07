/**
 * SSE 分帧（round48 票 205 / ADR 0083）。
 *
 * <p>这几个用例钉的是 round21 踩过的坑：帧必须按 `\n\n` 切，不能猜子串；
 * 半帧要留到下一块；`data:` 只有在同一帧里先出现 `event:` 时才成立。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { streamAnswer } from '../api'
import { parseFrame, SseFrameReader } from './sse'

describe('parseFrame', () => {
  it('把一帧解析成 event/data 对', () => {
    expect(parseFrame('event: token\ndata: "你好"')).toEqual([{ event: 'token', data: '"你好"' }])
  })

  it('data 行前面没有 event 时忽略（与下沉前一致）', () => {
    expect(parseFrame('data: orphan\n\nevent: done\ndata: {}')).toEqual([{ event: 'done', data: '{}' }])
  })

  it('同一帧里多条 data 各自成事件', () => {
    expect(parseFrame('event: token\ndata: "a"\ndata: "b"')).toEqual([
      { event: 'token', data: '"a"' },
      { event: 'token', data: '"b"' },
    ])
  })
})

describe('SseFrameReader', () => {
  it('一次 push 里有多帧时全部返回，帧边界按 \\n\\n', () => {
    const reader = new SseFrameReader()
    expect(reader.push('event: status\ndata: {"label":"识别意图"}\n\nevent: token\ndata: "答"\n\n')).toEqual([
      { event: 'status', data: '{"label":"识别意图"}' },
      { event: 'token', data: '"答"' },
    ])
  })

  it('跨 chunk 的半帧留到下一块再解析', () => {
    const reader = new SseFrameReader()
    expect(reader.push('event: token\nda')).toEqual([])
    expect(reader.push('ta: "你')).toEqual([])
    expect(reader.push('好"\n\n')).toEqual([{ event: 'token', data: '"你好"' }])
  })

  it('一帧结束后事件名不留给下一帧', () => {
    const reader = new SseFrameReader()
    expect(reader.push('event: token\ndata: "a"\n\ndata: "b"\n\n')).toEqual([{ event: 'token', data: '"a"' }])
  })
})

/**
 * 帧名解析的对偶面：`streamAnswer` 把 `rate_limited`（无 done）与 `status.state=ABORTED`
 * 从流里带进响应体。这两类收尾以前只剩「没收到 done」一条通用失败，客户端说不出为什么。
 */
describe('streamAnswer 的限流与中断帧', () => {
  afterEach(() => vi.unstubAllGlobals())

  const streamOf = (frames: string) =>
    vi.stubGlobal('fetch', vi.fn(async () => new Response(frames, { status: 200 })))

  it('解析 rate_limited：带出 retryAfterMs 与 message，complete 仍为 false', async () => {
    streamOf(
      'event: meta\ndata: {}\n\n'
      + 'event: fallback\ndata: {"reason":"RATE_LIMITED"}\n\n'
      + 'event: rate_limited\ndata: {"retryAfterMs":1500,"message":"当前咨询人数较多，请稍后再试。"}\n\n',
    )
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined)

    expect(result.status).toBe(200)
    expect((result.body as { complete: boolean }).complete).toBe(false)
    expect((result.body as { rateLimited: unknown }).rateLimited).toEqual({
      retryAfterMs: 1500,
      message: '当前咨询人数较多，请稍后再试。',
    })
  })

  it('rate_limited 的非法 retryAfterMs 归 0，缺省 message 为空串', async () => {
    streamOf('event: rate_limited\ndata: {"retryAfterMs":"soon"}\n\n')
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined)

    expect((result.body as { rateLimited: unknown }).rateLimited).toEqual({ retryAfterMs: 0, message: '' })
  })

  it('解析 ABORTED 状态帧：带出 label/detail，且该帧仍进 trace', async () => {
    streamOf(
      'event: status\ndata: {"state":"ABORTED","label":"本轮中断","detail":"上游模型超时"}\n\n',
    )
    const onTrace = vi.fn()
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined, onTrace)

    expect((result.body as { aborted: unknown }).aborted).toEqual({
      label: '本轮中断',
      detail: '上游模型超时',
    })
    expect(onTrace).toHaveBeenCalledWith({ kind: 'state', label: '本轮中断' })
  })

  it('普通 status 帧不算中断；没有限流/中断帧时两个字段都是 null', async () => {
    streamOf(
      'event: status\ndata: {"label":"识别意图"}\n\n'
      + 'event: token\ndata: "答"\n\n'
      + 'event: done\ndata: {"answerId":"a-1"}\n\n',
    )
    const result = await streamAnswer('token', '在吗', 'conv-1', () => undefined)

    const body = result.body as { rateLimited: unknown; aborted: unknown }
    expect(body.rateLimited).toBeNull()
    expect(body.aborted).toBeNull()
  })
})

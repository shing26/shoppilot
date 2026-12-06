/**
 * 买家反馈回执（b3-sp-feedback）。
 *
 * <p>这里守的是那条曾把「没落库」显示成「已评价」的路径：网关在 biz-mock 不可达时
 * 仍回 HTTP 200，只是 `feedbackId` 为 null。旧实现只看 2xx，于是第一条用例会红：
 * 消息被标成 done、草稿被清掉，买家以为票投出去了。
 */
import { describe, expect, it } from 'vitest'
import type { ApiResult } from 'frontend-shared'
import { settleFeedback, type FeedbackTarget } from './App.vue'
import type { FeedbackAck } from './api'

const EMPTY_ACK: FeedbackAck = {
  feedbackId: null,
  reviewQueued: false,
  ticketId: null,
  ruleIds: [],
}

function ack(body: ApiResult<FeedbackAck>['body'], status = 200): ApiResult<FeedbackAck> {
  return { status, body }
}

/** 提交中的消息：`submitFeedback` 在发请求前就是这样标的。 */
function sendingTarget(): FeedbackTarget {
  return { feedbackState: 'sending', feedbackError: '' }
}

describe('买家反馈回执', () => {
  it('HTTP 200 但 feedbackId 为空：回到错误态、不算已评价、草稿保留', () => {
    const target = sendingTarget()
    const draft = { index: 0, verdict: 'DOWN' as const }

    const remaining = settleFeedback(target, draft, ack(EMPTY_ACK), '反馈没发出去，可以再试一次')

    // 不得标成已评价：状态退回未评、feedback 不写。
    expect(target.feedbackState).not.toBe('done')
    expect(target.feedbackState).toBeUndefined()
    expect(target.feedback).toBeUndefined()
    // 可见错误要能告诉买家「没送达」，而不是静默成功。
    expect(target.feedbackError).toBe('反馈未送达，请重试')
    // 草稿（评哪条、投什么票）原样保留，原因也还在页面上，可以直接重试。
    expect(remaining).toBe(draft)
    expect(remaining).toEqual({ index: 0, verdict: 'DOWN' })
  })

  it('HTTP 200 且 feedbackId 非空：进入 done，草稿清空', () => {
    const target = sendingTarget()
    const draft = { index: 2, verdict: 'UP' as const }

    const remaining = settleFeedback(
      target,
      draft,
      ack({ ...EMPTY_ACK, feedbackId: 'fb-7f3c' }),
      '反馈没发出去，可以再试一次',
    )

    expect(target.feedbackState).toBe('done')
    expect(target.feedback).toBe('UP')
    expect(target.feedbackError).toBe('')
    expect(remaining).toBeNull()
  })

  it('非 2xx：保留草稿并展示下游文案', () => {
    const target = sendingTarget()
    const draft = { index: 1, verdict: 'DOWN' as const }

    const remaining = settleFeedback(
      target,
      draft,
      ack({ message: '下游超时' }, 502),
      '下游超时',
    )

    expect(target.feedbackState).toBeUndefined()
    expect(target.feedback).toBeUndefined()
    expect(target.feedbackError).toBe('下游超时')
    expect(remaining).toBe(draft)
  })
})

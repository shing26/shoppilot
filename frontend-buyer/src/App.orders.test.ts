/**
 * 刷新后展开卡（b4-sp-orders）—— 从用户入口走，而不是只测零件。
 *
 * <p>审计发现 `refreshOrders()` 只更新列表：展开中的卡停在首次展开那一刻的状态与退款进度，
 * 而 `docs/trial/trial-script.md` 的 T06 正是让买家「刷新订单卡」读回审批结果。
 *
 * <p>上一版测试只调用了 `expandedOrderToReload()` / `loadExpandedOrder()` 两个 helper，
 * 把 `refreshOrders()` 改回「只刷列表」仍然全绿——零件对，接线断。这里改为实例化
 * `createOrdersPanel()`（`<script setup>` 用的同一份状态机），从 `toggleOrder()` /
 * `refreshOrders()` 这两个真正的用户入口驱动，断言：
 * 展开 → 刷新 → 详情与物流各重拉一次、卡片读到的退款进度/物流节点变成新值；
 * 切换与收起后在途响应到达必须丢弃；收起后刷新不再发详情请求。
 *
 * <p>仓库没有 jsdom / `@vue/test-utils`，契约也禁止新增依赖，因此「卡片渲染」断言落在
 * `orderDetail` / `orderLogistics` 这两个直接喂给 `SideActivity` 的响应式状态上。
 */
import { describe, expect, it, vi } from 'vitest'
import type { ApiResult } from 'frontend-shared'
import { createOrdersPanel } from './App.vue'
import type { MyOrder, OrderAddress, OrderDetail, OrderLogistics } from './api'

const ADDRESS: OrderAddress = {
  receiverName: '林夏',
  receiverPhone: '138****5678',
  province: '浙江省',
  city: '杭州市',
  district: '西湖区',
  detailAddress: '文三路 1 号',
}

function orderOf(orderNo: string): MyOrder {
  return {
    orderNo,
    amountFen: 19900,
    status: 'SHIPPED',
    categoryName: '女装',
    serviceFlags: [],
    createdAt: '2026-12-01T02:00:00Z',
  }
}

function detailOf(orderNo: string, refundReview: string | null): OrderDetail {
  return {
    orderNo,
    amountFen: 19900,
    status: 'SHIPPED',
    categoryName: '女装',
    serviceFlags: [],
    address: ADDRESS,
    addressVersion: 1,
    createdAt: '2026-12-01T02:00:00Z',
    paidAt: '2026-12-01T02:05:00Z',
    shippedAt: '2026-12-02T02:00:00Z',
    deliveredAt: null,
    refundReview,
    payoutBoundary: refundReview ? 'PAYMENT_CHANNEL' : null,
  }
}

function logisticsOf(orderNo: string, description: string): OrderLogistics {
  return {
    orderNo,
    cpCode: 'SF',
    cpName: '顺丰',
    trackingNo: 'SF1234567890',
    nodes: [{ seq: 1, nodeCode: 'IN_TRANSIT', description, occurredAt: '2026-12-03T02:00:00Z' }],
  }
}

interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T) => void
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((settle) => {
    resolve = settle
  })
  return { promise, resolve }
}

/** 让已排队的微任务跑完，直到 predicate 成立（用于等入口函数走到发请求那一步）。 */
async function until(predicate: () => boolean) {
  for (let i = 0; i < 20 && !predicate(); i += 1) {
    await Promise.resolve()
  }
  expect(predicate()).toBe(true)
}

interface PanelOptions {
  token?: string | null
  detail?: (orderNo: string) => ApiResult<OrderDetail>
  logistics?: (orderNo: string) => ApiResult<OrderLogistics>
}

function makePanel(options: PanelOptions = {}) {
  const fetchOrders = vi.fn(
    async (_token: string): Promise<ApiResult<MyOrder[]>> => ({
      status: 200,
      body: [orderOf('SP-1'), orderOf('SP-2')],
    }),
  )
  const fetchDetail = vi.fn(async (_token: string, orderNo: string): Promise<ApiResult<OrderDetail>> => (
    options.detail?.(orderNo) ?? { status: 200, body: detailOf(orderNo, 'PENDING_REVIEW') }
  ))
  const fetchLogistics = vi.fn(
    async (_token: string, orderNo: string): Promise<ApiResult<OrderLogistics>> => (
      options.logistics?.(orderNo) ?? { status: 200, body: logisticsOf(orderNo, '包裹已发出') }
    ),
  )
  const panel = createOrdersPanel({
    token: () => (options.token === undefined ? 'token' : options.token),
    fetchOrders,
    fetchDetail,
    fetchLogistics,
    describeFailure: (result) => (result.status === 0 ? '网关不可达' : `HTTP ${result.status}`),
  })
  return { panel, fetchOrders, fetchDetail, fetchLogistics }
}

describe('刷新后展开卡', () => {
  it('展开某单后点刷新：详情与物流各重拉一次，卡片读到新的退款进度', async () => {
    let refundReview = 'PENDING_REVIEW'
    let latestNode = '包裹已发出'
    const { panel, fetchOrders, fetchDetail, fetchLogistics } = makePanel({
      detail: (orderNo) => ({ status: 200, body: detailOf(orderNo, refundReview) }),
      logistics: (orderNo) => ({ status: 200, body: logisticsOf(orderNo, latestNode) }),
    })

    // 用户入口：点开订单卡。
    await panel.toggleOrder('SP-1')
    expect(panel.expandedOrderNo.value).toBe('SP-1')
    expect(panel.orderDetail.value?.refundReview).toBe('PENDING_REVIEW')

    // 两次读取之间审批结果落地。
    refundReview = 'RELEASED'
    latestNode = '退款已到账'
    await panel.refreshOrders()

    expect(fetchOrders).toHaveBeenCalledTimes(1)
    // 展开一次 + 刷新一次；刷新时对仍是展开中的这一单重拉。
    expect(fetchDetail).toHaveBeenCalledTimes(2)
    expect(fetchLogistics).toHaveBeenCalledTimes(2)
    expect(fetchDetail).toHaveBeenLastCalledWith('token', 'SP-1')
    expect(fetchLogistics).toHaveBeenLastCalledWith('token', 'SP-1')
    // 卡片渲染的就是这两个字段（SideActivity 的 order-detail / order-logistics）。
    expect(panel.orderDetail.value?.refundReview).toBe('RELEASED')
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('退款已到账')
  })

  it('切换订单后，旧订单的响应到达被丢弃，新卡不被覆盖', async () => {
    const detailWaits = new Map<string, Deferred<ApiResult<OrderDetail>>>()
    const logisticsWaits = new Map<string, Deferred<ApiResult<OrderLogistics>>>()
    const fetchDetail = vi.fn((_token: string, orderNo: string) => {
      const wait = deferred<ApiResult<OrderDetail>>()
      detailWaits.set(orderNo, wait)
      return wait.promise
    })
    const fetchLogistics = vi.fn((_token: string, orderNo: string) => {
      const wait = deferred<ApiResult<OrderLogistics>>()
      logisticsWaits.set(orderNo, wait)
      return wait.promise
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1'), orderOf('SP-2')] }),
      fetchDetail,
      fetchLogistics,
      describeFailure: () => '',
    })

    const pendingA = panel.toggleOrder('SP-1')
    const pendingB = panel.toggleOrder('SP-2')
    expect(detailWaits.has('SP-1')).toBe(true)
    expect(detailWaits.has('SP-2')).toBe(true)

    // 用户已经在看 SP-2，SP-1 的慢响应这时才回来。
    detailWaits.get('SP-1')!.resolve({ status: 200, body: detailOf('SP-1', 'RELEASED') })
    logisticsWaits.get('SP-1')!.resolve({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })
    await pendingA
    expect(panel.expandedOrderNo.value).toBe('SP-2')
    expect(panel.orderDetail.value).toBeNull()
    expect(panel.orderLogistics.value).toBeNull()

    // SP-2 自己的响应照常写回。
    detailWaits.get('SP-2')!.resolve({ status: 200, body: detailOf('SP-2', 'PENDING_REVIEW') })
    logisticsWaits.get('SP-2')!.resolve({ status: 200, body: logisticsOf('SP-2', '新单轨迹') })
    await pendingB
    expect(panel.orderDetail.value?.orderNo).toBe('SP-2')
    expect(panel.orderLogistics.value?.orderNo).toBe('SP-2')
  })

  it('收起后，旧响应到达被丢弃，卡片保持收起', async () => {
    const detailWait = deferred<ApiResult<OrderDetail>>()
    const logisticsWait = deferred<ApiResult<OrderLogistics>>()
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1')] }),
      fetchDetail: () => detailWait.promise,
      fetchLogistics: () => logisticsWait.promise,
      describeFailure: () => '',
    })

    const pending = panel.toggleOrder('SP-1')
    await panel.toggleOrder('SP-1') // 再点一次 = 收起
    expect(panel.expandedOrderNo.value).toBe('')

    detailWait.resolve({ status: 200, body: detailOf('SP-1', 'RELEASED') })
    logisticsWait.resolve({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })
    await pending

    expect(panel.orderDetail.value).toBeNull()
    expect(panel.orderLogistics.value).toBeNull()
    expect(panel.expandedOrderNo.value).toBe('')
  })

  it('刷新在途时切到别的单：刷新响应到达被丢弃，不覆盖新卡', async () => {
    let phase: 'expand' | 'refresh' = 'expand'
    let refreshDetail: Deferred<ApiResult<OrderDetail>> | null = null
    let refreshLogistics: Deferred<ApiResult<OrderLogistics>> | null = null
    const fetchDetail = vi.fn((_token: string, orderNo: string) => {
      if (phase === 'expand' || orderNo !== 'SP-1') {
        return Promise.resolve<ApiResult<OrderDetail>>({ status: 200, body: detailOf(orderNo, 'PENDING_REVIEW') })
      }
      refreshDetail = deferred<ApiResult<OrderDetail>>()
      return refreshDetail.promise
    })
    const fetchLogistics = vi.fn((_token: string, orderNo: string) => {
      if (phase === 'expand' || orderNo !== 'SP-1') {
        return Promise.resolve<ApiResult<OrderLogistics>>({ status: 200, body: logisticsOf(orderNo, '新单轨迹') })
      }
      refreshLogistics = deferred<ApiResult<OrderLogistics>>()
      return refreshLogistics.promise
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1'), orderOf('SP-2')] }),
      fetchDetail,
      fetchLogistics,
      describeFailure: () => '',
    })

    await panel.toggleOrder('SP-1')
    phase = 'refresh'
    const refreshing = panel.refreshOrders()
    // 等刷新走到重拉 SP-1 详情那一步（响应被扣住）。
    await until(() => refreshDetail !== null && refreshLogistics !== null)

    // 刷新还没回来，用户切到 SP-2。
    await panel.toggleOrder('SP-2')
    expect(panel.orderDetail.value?.orderNo).toBe('SP-2')

    refreshDetail!.resolve({ status: 200, body: detailOf('SP-1', 'RELEASED') })
    refreshLogistics!.resolve({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })
    await refreshing

    expect(panel.orderDetail.value?.orderNo).toBe('SP-2')
    expect(panel.orderDetail.value?.refundReview).toBe('PENDING_REVIEW')
    expect(panel.orderLogistics.value?.orderNo).toBe('SP-2')
  })

  it('收起后刷新、以及从未展开时刷新：只拉列表，不再拉详情', async () => {
    const { panel, fetchOrders, fetchDetail, fetchLogistics } = makePanel()

    // 从未展开：刷新只拉列表。
    await panel.refreshOrders()
    expect(fetchOrders).toHaveBeenCalledTimes(1)
    expect(fetchDetail).not.toHaveBeenCalled()
    expect(fetchLogistics).not.toHaveBeenCalled()

    // 展开再收起：之后的刷新仍然只拉列表。
    await panel.toggleOrder('SP-1')
    await panel.toggleOrder('SP-1')
    const detailCalls = fetchDetail.mock.calls.length
    const logisticsCalls = fetchLogistics.mock.calls.length
    await panel.refreshOrders()
    expect(fetchOrders).toHaveBeenCalledTimes(2)
    expect(fetchDetail.mock.calls.length).toBe(detailCalls)
    expect(fetchLogistics.mock.calls.length).toBe(logisticsCalls)
  })

  it('刷新时物流失败：详情与退款进度照常更新，物流保留旧值', async () => {
    let logisticsFails = false
    const { panel } = makePanel({
      detail: (orderNo) => ({ status: 200, body: detailOf(orderNo, 'RELEASED') }),
      logistics: (orderNo) => (logisticsFails
        ? { status: 502, body: { message: '物流服务暂时不可用' } }
        : { status: 200, body: logisticsOf(orderNo, '包裹已发出') }),
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('包裹已发出')

    logisticsFails = true
    await panel.refreshOrders()

    expect(panel.orderDetail.value?.refundReview).toBe('RELEASED')
    // 静默刷新：失败的那一路保留卡上已有内容，不清空。
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('包裹已发出')
  })
})

/**
 * 物流失败不再伪装空态（b5-sp-logistics）—— 从用户入口走，而不是只测零件。
 *
 * <p>审计发现物流加载只有 `status === 200` 分支：非 2xx、网络异常与 200 但回执解析失败
 * 都会让 `orderLogistics` 停在 null，而卡片把 null 画成「还没有物流轨迹」。买家看到的是
 * 「这单还没发货」，实际是查询失败，也没有重试入口。
 *
 * <p>这里实例化 `createOrdersPanel()`（`<script setup>` 用的同一份状态机），从
 * `toggleOrder()` / `retryLogistics()` / `refreshOrders()` 这三个用户入口驱动：
 * 展开 → 注入物流失败 → 断言错误态 → 点重试（调用 `retryLogistics()`，即卡片按钮的
 * 唯一动作）→ 断言只重拉物流并渲染回轨迹。
 *
 * <p>多数断言落在喂给 `OrderCard` 的 `orderLogistics` / `orderLogisticsError` 响应式状态上。
 * 涉及「按钮是否真的渲染成 disabled / 加载文案」的那条用 `vue/server-renderer` 把真实
 * `OrderCard` 渲成 HTML：它随 `vue` 一起来，不是新增依赖，也不需要 jsdom。
 */
import { createSSRApp, h, provide, reactive } from 'vue'
import { renderToString } from 'vue/server-renderer'
import { describe, expect, it, vi } from 'vitest'
import type { ApiResult } from 'frontend-shared'
import { createOrdersPanel } from './App.vue'
import type { MyOrder, OrderAddress, OrderDetail, OrderLogistics } from './api'
import OrderCard, { ORDER_LOGISTICS_FAILURE_KEY } from './components/OrderCard.vue'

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

function detailOf(orderNo: string): OrderDetail {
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
    refundReview: null,
    payoutBoundary: null,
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

function emptyLogisticsOf(orderNo: string): OrderLogistics {
  return { orderNo, cpCode: null, cpName: null, trackingNo: null, nodes: [] }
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

interface PanelOptions {
  token?: string | null
  detail?: (orderNo: string) => ApiResult<OrderDetail>
  logistics?: (orderNo: string) => ApiResult<OrderLogistics>
}

/** `<script setup>` 注入的真实失败文案形状：非 2xx 给出状态码，网络异常给出「网关不可达」。 */
function describeFailure(result: ApiResult<unknown>): string {
  return result.status === 0 ? '网关不可达' : `HTTP ${result.status}`
}

function makePanel(options: PanelOptions = {}) {
  const fetchOrders = vi.fn(
    async (_token: string): Promise<ApiResult<MyOrder[]>> => ({
      status: 200,
      body: [orderOf('SP-1'), orderOf('SP-2')],
    }),
  )
  const fetchDetail = vi.fn(
    async (_token: string, orderNo: string): Promise<ApiResult<OrderDetail>> => (
      options.detail?.(orderNo) ?? { status: 200, body: detailOf(orderNo) }
    ),
  )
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
    describeFailure,
  })
  return { panel, fetchOrders, fetchDetail, fetchLogistics }
}

/**
 * 把真实 `OrderCard` 渲成 HTML（b5-sp-logistics）。
 *
 * <p>测「在途时按钮是 disabled 且写着重试中…」必须看真实渲染结果，不能只看状态。
 * `vue/server-renderer` 随 `vue` 一起发布，`@vue/server-renderer` 已是 `vue` 的依赖，
 * 因此不新增任何包；也不依赖 jsdom。
 */
async function renderExpandedCard(
  panel: ReturnType<typeof createOrdersPanel>,
  logistics: OrderLogistics | null,
): Promise<string> {
  const app = createSSRApp({
    setup() {
      // 与 App.vue 的 provide 同形：同一份状态、同一个重试入口。
      provide(ORDER_LOGISTICS_FAILURE_KEY, reactive({
        error: panel.orderLogisticsError,
        loading: panel.orderLogisticsLoading,
        retry: panel.retryLogistics,
      }))
      return () => h(OrderCard, {
        order: orderOf('SP-1'),
        expanded: true,
        detail: panel.orderDetail.value,
        logistics,
        loading: false,
        error: '',
      })
    },
  })
  return renderToString(app)
}

describe('物流失败不再伪装空态', () => {
  it('物流接口 502：展开卡进入错误态，详情照常渲染', async () => {
    const { panel } = makePanel({
      logistics: () => ({ status: 502, body: { message: '物流服务暂时不可用' } }),
    })

    // 用户入口：点开订单卡。
    await panel.toggleOrder('SP-1')

    expect(panel.expandedOrderNo.value).toBe('SP-1')
    expect(panel.orderDetail.value?.orderNo).toBe('SP-1')
    // 失败不等于「确实没有轨迹」：数据为空，但要有一句明确的失败文案。
    expect(panel.orderLogistics.value).toBeNull()
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')
    expect(panel.orderLogisticsError.value).toContain('HTTP 502')
  })

  it('网络异常与回执解析失败也进入错误态，而不是空态', async () => {
    const unreachable = makePanel({
      logistics: () => ({ status: 0, body: { message: '网关不可达（Failed to fetch）' } }),
    })
    await unreachable.panel.toggleOrder('SP-1')
    expect(unreachable.panel.orderLogistics.value).toBeNull()
    expect(unreachable.panel.orderLogisticsError.value).toContain('物流查询失败')
    expect(unreachable.panel.orderLogisticsError.value).toContain('网关不可达')

    // `request()` 在响应体不是 JSON 时仍返回 HTTP 200 加 `{message}`：只看状态码会把
    // 「回执解析失败」当成「没有轨迹」（这正是审计里被伪装的那条路径）。
    const unparsable = makePanel({
      logistics: () => ({ status: 200, body: { message: '上游返回了非 JSON 响应' } }),
    })
    await unparsable.panel.toggleOrder('SP-1')
    expect(unparsable.panel.orderLogistics.value).toBeNull()
    expect(unparsable.panel.orderLogisticsError.value).toContain('物流查询失败')
    expect(unparsable.panel.orderLogisticsError.value).toContain('回执无法解析')
    expect(unparsable.panel.orderDetail.value?.orderNo).toBe('SP-1')
  })

  it('200 且节点为空：才是原来的「还没有轨迹」空态', async () => {
    const { panel } = makePanel({
      logistics: (orderNo) => ({ status: 200, body: emptyLogisticsOf(orderNo) }),
    })

    await panel.toggleOrder('SP-1')

    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogistics.value).not.toBeNull()
    expect(panel.orderLogistics.value?.nodes).toEqual([])
  })

  it('点重试：只重拉当前展开订单的物流，成功后切回轨迹', async () => {
    let fails = true
    const { panel, fetchOrders, fetchDetail, fetchLogistics } = makePanel({
      logistics: (orderNo) => (fails
        ? { status: 502, body: { message: '物流服务暂时不可用' } }
        : { status: 200, body: logisticsOf(orderNo, '包裹已签收') }),
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')

    fails = false
    // 卡片上的「重试」按钮唯一动作就是它。
    await panel.retryLogistics()

    // 展开一次 + 重试一次；列表与详情不重拉。
    expect(fetchLogistics).toHaveBeenCalledTimes(2)
    expect(fetchLogistics).toHaveBeenLastCalledWith('token', 'SP-1')
    expect(fetchDetail).toHaveBeenCalledTimes(1)
    expect(fetchOrders).not.toHaveBeenCalled()
    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogistics.value?.orderNo).toBe('SP-1')
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('包裹已签收')
  })

  it('重试仍失败：保持错误态并解除禁用', async () => {
    const { panel, fetchLogistics } = makePanel({
      logistics: () => ({ status: 502, body: { message: '物流服务暂时不可用' } }),
    })

    await panel.toggleOrder('SP-1')
    await panel.retryLogistics()

    expect(fetchLogistics).toHaveBeenCalledTimes(2)
    expect(panel.orderLogistics.value).toBeNull()
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')
    expect(panel.orderLogisticsLoading.value).toBe(false)
  })

  it('重试在途时按钮禁用：重复点击不再发请求', async () => {
    const retryWait = deferred<ApiResult<OrderLogistics>>()
    let phase: 'expand' | 'retry' = 'expand'
    const fetchLogistics = vi.fn((_token: string, _orderNo: string): Promise<ApiResult<OrderLogistics>> => {
      if (phase === 'expand') {
        return Promise.resolve<ApiResult<OrderLogistics>>({ status: 502, body: { message: '物流服务暂时不可用' } })
      }
      return retryWait.promise
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1')] }),
      fetchDetail: async (_token, orderNo) => ({ status: 200, body: detailOf(orderNo) }),
      fetchLogistics,
      describeFailure,
    })

    await panel.toggleOrder('SP-1')
    phase = 'retry'
    const pending = panel.retryLogistics()

    // 请求在途：卡片据此禁用「重试」按钮；再点一次不应再发请求。
    expect(panel.orderLogisticsLoading.value).toBe(true)
    await panel.retryLogistics()
    expect(fetchLogistics).toHaveBeenCalledTimes(2)

    retryWait.resolve({ status: 200, body: logisticsOf('SP-1', '包裹已签收') })
    await pending
    expect(panel.orderLogisticsLoading.value).toBe(false)
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('包裹已签收')
  })

  it('重试在途：错误文案、禁用按钮与「重试中…」仍真实渲染，成功后切回轨迹', async () => {
    const retryWait = deferred<ApiResult<OrderLogistics>>()
    let phase: 'expand' | 'retry' = 'expand'
    const fetchLogistics = vi.fn((_token: string, _orderNo: string): Promise<ApiResult<OrderLogistics>> => {
      if (phase === 'expand') {
        return Promise.resolve<ApiResult<OrderLogistics>>({ status: 502, body: { message: '物流服务暂时不可用' } })
      }
      return retryWait.promise
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1')] }),
      fetchDetail: async (_token, orderNo) => ({ status: 200, body: detailOf(orderNo) }),
      fetchLogistics,
      describeFailure,
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')

    phase = 'retry'
    const pending = panel.retryLogistics()

    // 在途：失败态不能先消失。渲染真实卡片看按钮——错误文案仍在、按钮 disabled、
    // 文案切到「重试中…」，而不是只剩一片「还没有轨迹」。
    const during = await renderExpandedCard(panel, panel.orderLogistics.value)
    expect(panel.orderLogisticsLoading.value).toBe(true)
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')
    expect(during).toContain('物流查询失败')
    expect(during).toMatch(/<button[^>]*disabled[^>]*>\s*重试中…\s*<\/button>/)
    expect(during).not.toContain('还没有物流轨迹')

    retryWait.resolve({ status: 200, body: logisticsOf('SP-1', '包裹已签收') })
    await pending

    // 成功后才清错误并切回轨迹。
    const after = await renderExpandedCard(panel, panel.orderLogistics.value)
    expect(panel.orderLogisticsLoading.value).toBe(false)
    expect(panel.orderLogisticsError.value).toBe('')
    expect(after).toContain('包裹已签收')
    expect(after).not.toContain('物流查询失败')
    expect(after).not.toContain('重试中…')
  })

  it('重试在途时切到别的订单：过期响应不覆盖新卡', async () => {
    const retryWait = deferred<ApiResult<OrderLogistics>>()
    let phase: 'expand' | 'retry' = 'expand'
    const fetchLogistics = vi.fn((_token: string, orderNo: string): Promise<ApiResult<OrderLogistics>> => {
      if (phase === 'retry' && orderNo === 'SP-1') return retryWait.promise
      if (orderNo === 'SP-1') {
        return Promise.resolve<ApiResult<OrderLogistics>>({ status: 502, body: { message: '物流服务暂时不可用' } })
      }
      return Promise.resolve<ApiResult<OrderLogistics>>({ status: 200, body: logisticsOf(orderNo, '新单轨迹') })
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1'), orderOf('SP-2')] }),
      fetchDetail: async (_token, orderNo) => ({ status: 200, body: detailOf(orderNo) }),
      fetchLogistics,
      describeFailure,
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')
    phase = 'retry'
    const pendingRetry = panel.retryLogistics()

    // 重试还没回来，用户切到 SP-2 并拿到它的轨迹。
    await panel.toggleOrder('SP-2')
    expect(panel.expandedOrderNo.value).toBe('SP-2')
    expect(panel.orderLogistics.value?.orderNo).toBe('SP-2')
    expect(panel.orderLogisticsError.value).toBe('')

    // SP-1 的旧重试这时才回来：序号已变，不得覆盖 SP-2。
    retryWait.resolve({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })
    await pendingRetry

    expect(panel.orderLogistics.value?.orderNo).toBe('SP-2')
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('新单轨迹')
    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogisticsLoading.value).toBe(false)
  })

  it('重试在途时收起：过期响应不把卡片又填上', async () => {
    const retryWait = deferred<ApiResult<OrderLogistics>>()
    let phase: 'expand' | 'retry' = 'expand'
    const fetchLogistics = vi.fn((): Promise<ApiResult<OrderLogistics>> => {
      if (phase === 'expand') {
        return Promise.resolve<ApiResult<OrderLogistics>>({ status: 502, body: { message: '物流服务暂时不可用' } })
      }
      return retryWait.promise
    })
    const panel = createOrdersPanel({
      token: () => 'token',
      fetchOrders: async () => ({ status: 200, body: [orderOf('SP-1')] }),
      fetchDetail: async (_token, orderNo) => ({ status: 200, body: detailOf(orderNo) }),
      fetchLogistics,
      describeFailure,
    })

    await panel.toggleOrder('SP-1')
    phase = 'retry'
    const pendingRetry = panel.retryLogistics()
    await panel.toggleOrder('SP-1') // 再点一次 = 收起
    expect(panel.expandedOrderNo.value).toBe('')

    retryWait.resolve({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })
    await pendingRetry

    expect(panel.expandedOrderNo.value).toBe('')
    expect(panel.orderLogistics.value).toBeNull()
    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogisticsLoading.value).toBe(false)
  })

  it('刷新后物流恢复：错误态清除，轨迹渲染', async () => {
    let fails = true
    const { panel, fetchOrders, fetchLogistics } = makePanel({
      logistics: (orderNo) => (fails
        ? { status: 502, body: { message: '物流服务暂时不可用' } }
        : { status: 200, body: logisticsOf(orderNo, '包裹已签收') }),
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogisticsError.value).toContain('物流查询失败')

    fails = false
    await panel.refreshOrders()

    expect(fetchOrders).toHaveBeenCalledTimes(1)
    expect(fetchLogistics).toHaveBeenCalledTimes(2)
    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogistics.value?.nodes[0]?.description).toBe('包裹已签收')
  })

  it('登出清空展开卡：物流错误态一并清掉', async () => {
    const { panel } = makePanel({
      logistics: () => ({ status: 502, body: { message: '物流服务暂时不可用' } }),
    })

    await panel.toggleOrder('SP-1')
    expect(panel.orderLogisticsError.value).not.toBe('')

    panel.resetOrders()

    expect(panel.expandedOrderNo.value).toBe('')
    expect(panel.orderLogistics.value).toBeNull()
    expect(panel.orderLogisticsError.value).toBe('')
    expect(panel.orderLogisticsLoading.value).toBe(false)
  })
})

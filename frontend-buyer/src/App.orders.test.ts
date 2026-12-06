/**
 * 刷新后展开卡（b4-sp-orders）。
 *
 * <p>审计发现 `refreshOrders()` 只更新列表：展开中的卡停在首次展开那一刻的状态与退款进度，
 * 而 `docs/trial/trial-script.md` 的 T06 正是让买家「刷新订单卡」读回审批结果。
 *
 * <p>本仓库没有 jsdom / `@vue/test-utils`，契约也禁止新增依赖，所以测的是
 * `refreshOrders()` 与 `toggleOrder()` 共用的两个模块作用域出口：
 * `expandedOrderToReload()`（该不该重拉、重拉哪张）与 `loadExpandedOrder()`（并行拉取 + 过期丢弃）。
 * 基线没有这两个出口，本文件第一条在旧实现上必红。
 */
import { describe, expect, it, vi } from 'vitest'
import type { ApiResult } from 'frontend-shared'
import { expandedOrderToReload, loadExpandedOrder } from './App.vue'
import type { OrderAddress, OrderDetail, OrderLogistics } from './api'

const ADDRESS: OrderAddress = {
  receiverName: '林夏',
  receiverPhone: '138****5678',
  province: '浙江省',
  city: '杭州市',
  district: '西湖区',
  detailAddress: '文三路 1 号',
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

describe('刷新后展开卡', () => {
  it('展开某单后刷新：详情与物流各重拉一次，并带回新的退款进度', async () => {
    const orders = [{ orderNo: 'SP-1' }, { orderNo: 'SP-2' }]
    const target = expandedOrderToReload('SP-1', orders)
    expect(target).toBe('SP-1')

    const fetchDetail = vi.fn(async (_token: string, orderNo: string): Promise<ApiResult<OrderDetail>> => ({
      status: 200,
      body: detailOf(orderNo, 'RELEASED'),
    }))
    const fetchLogistics = vi.fn(async (_token: string, orderNo: string): Promise<ApiResult<OrderLogistics>> => ({
      status: 200,
      body: logisticsOf(orderNo, '已到达杭州转运中心'),
    }))

    const data = await loadExpandedOrder(
      'token',
      target,
      fetchDetail,
      fetchLogistics,
      () => true,
      () => '详情暂时读不到',
    )

    expect(fetchDetail).toHaveBeenCalledTimes(1)
    expect(fetchLogistics).toHaveBeenCalledTimes(1)
    expect(fetchDetail).toHaveBeenCalledWith('token', 'SP-1')
    expect(fetchLogistics).toHaveBeenCalledWith('token', 'SP-1')
    // 卡片画的是 detail.refundReview 与物流首节点，这两个就是「刷新后看到新进度」。
    expect(data?.detail?.refundReview).toBe('RELEASED')
    expect(data?.logistics?.nodes[0]?.description).toBe('已到达杭州转运中心')
  })

  it('切换订单后，旧订单的刷新响应到达被丢弃', async () => {
    let expandedOrderNo = 'SP-1'
    let orderLoadSeq = 1

    let resolveDetail!: (value: ApiResult<OrderDetail>) => void
    let resolveLogistics!: (value: ApiResult<OrderLogistics>) => void
    const fetchDetail = vi.fn(
      () => new Promise<ApiResult<OrderDetail>>((resolve) => { resolveDetail = resolve }),
    )
    const fetchLogistics = vi.fn(
      () => new Promise<ApiResult<OrderLogistics>>((resolve) => { resolveLogistics = resolve }),
    )

    // 与 App.vue 的 orderLoadGuard 同构：序号 + 订单号都必须是当前那张卡。
    const pending = loadExpandedOrder(
      'token',
      'SP-1',
      fetchDetail,
      fetchLogistics,
      () => orderLoadSeq === 1 && expandedOrderNo === 'SP-1',
      () => '',
    )

    // 用户切到 SP-2：展开号与读取序号都变了。
    expandedOrderNo = 'SP-2'
    orderLoadSeq += 1
    resolveDetail({ status: 200, body: detailOf('SP-1', 'RELEASED') })
    resolveLogistics({ status: 200, body: logisticsOf('SP-1', '旧单轨迹') })

    expect(await pending).toBeNull()
  })

  it('没有展开订单、或该单已不在列表里：刷新只拉列表', () => {
    expect(expandedOrderToReload('', [{ orderNo: 'SP-1' }])).toBe('')
    expect(expandedOrderToReload('SP-9', [{ orderNo: 'SP-1' }])).toBe('')
  })

  it('物流失败时详情照样可用，物流一路为 null 由调用方保留旧值', async () => {
    const data = await loadExpandedOrder(
      'token',
      'SP-1',
      async () => ({ status: 200, body: detailOf('SP-1', 'PENDING_REVIEW') }),
      async () => ({ status: 502, body: { message: '物流服务暂时不可用' } }),
      () => true,
      (failure) => (failure.status === 200 ? '' : '详情暂时读不到'),
    )

    expect(data?.detail?.refundReview).toBe('PENDING_REVIEW')
    expect(data?.logistics).toBeNull()
    expect(data?.error).toBe('')
  })
})

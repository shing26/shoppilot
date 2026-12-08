/**
 * 运营视图的纯函数（S-P1 / 票 246）。
 *
 * <p>口径文案属于契约的一部分：拦截数只存在于本进程，重启清零；审批时延是
 * 「提案 → 审核完成」的推导值，不是审核员操作耗时。把这些句子钉在纯函数里，
 * 组件就不必各自复制一份容易写错的说明。
 */

/** `guardBlocks.semantics` 的固定文案；未知语义原样暴露，不冒充「今日全量」。 */
export function guardBlocksCaption(semantics: string | null | undefined): string {
  if (semantics === 'process_local_day') return '今日（进程内，重启清零）'
  return '今日（口径未标注）'
}

/** 审批时延：无样本返回「暂无样本」，不让 0 秒看起来像瞬间完成。 */
export function latencyText(seconds: number | null | undefined): string {
  if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return '暂无样本'
  if (seconds < 60) return `${seconds.toFixed(1)} 秒`
  const rounded = Math.round(seconds)
  const hours = Math.floor(rounded / 3600)
  const minutes = Math.floor((rounded % 3600) / 60)
  const rest = rounded % 60
  if (hours > 0) return `${hours} 小时 ${minutes} 分`
  return `${minutes} 分 ${rest} 秒`
}

/** 漏斗占比；分母为 0 时显示「—」，不写成 0.0%。 */
export function funnelShare(part: number, total: number): string {
  if (!Number.isFinite(total) || total <= 0) return '—'
  return `${((part / total) * 100).toFixed(1)}%`
}

/** 审计动作的可读名；未知动作原样透出，避免把新事件静默吞掉。 */
export function auditActionLabel(action: string): string {
  if (action === 'REFUND_APPROVED') return '放行'
  if (action === 'REFUND_REJECTED') return '驳回'
  return action
}

/** 审计事件的操作者；未验签要显式标出，不能和已验签账号看起来一样。 */
export function actorText(actor: string | null | undefined, authenticated: boolean): string {
  if (!actor) return '—'
  return authenticated ? actor : `${actor}（未验签）`
}

/** 审计完整性摘要：分母是已审核条数，缺失点名到 refundId。 */
export function auditCompletenessText(reviewed: number, complete: number, missing: number): string {
  if (reviewed <= 0) return '暂无已审核样本'
  if (missing <= 0) return `${complete}/${reviewed} 条有且仅有一条已验签审计`
  return `${complete}/${reviewed} 条完整，缺 ${missing} 条`
}

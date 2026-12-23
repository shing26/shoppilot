/**
 * 渠道会话文案（B9-A，审计 #6）。
 *
 * <p>会话收件箱同时收两类来源：飞书（`feishu`）与网页挂件访客（`web`，见
 * `WidgetController` 的 `conversationId = "web:" + visitorId`）。工作台此前把两处都写死成
 * 「飞书」——提示、空态、placeholder、按钮与成功回执都在替网页会话承诺一件没有发生的事：
 * `ChannelInboxController.reply` 只在 `feishu` 渠道真的推送，网页会话只落库。
 *
 * <p>这里把渠道相关文案收成一个纯模块：组件只负责渲染，`App.vue` 只负责按回执选一句提示。
 * 未知渠道回落原值 / 不声称已送达，避免再为一个新渠道编造投递路径。
 */

/** 飞书渠道：回复会真的发回飞书。 */
export const FEISHU_CHANNEL = 'feishu'

/** 网页挂件访客：回复只记入会话，访客端不会实时收到。 */
export const WEB_CHANNEL = 'web'

/** 渠道会话提示：同时说明两种来源，不再一概称飞书（AC12）；也不把只读留痕叫「收件箱」。 */
export const CHANNEL_INBOX_HINT =
  '飞书与网页访客的会话都归集在这里。接管后 Agent 不再自动回复：飞书回复会直接发回飞书，'
  + '网页会话的回复只记入会话；新消息走 SSE 实时推送。'

/** 空态：两种来源都可能来消息（AC12）。 */
export const CHANNEL_EMPTY = '还没有渠道会话；飞书或网页访客来消息后会出现在这里。'

/** 渠道标签：`feishu`/`web` 换成中文，未知渠道原样返回（AC9）。 */
export function channelLabel(channel: string): string {
  if (channel === FEISHU_CHANNEL) return '飞书'
  if (channel === WEB_CHANNEL) return '网页访客'
  return channel
}

/** 回复框 placeholder：只有飞书能承诺「直接发到飞书」（AC10）。 */
export function replyPlaceholder(channel: string): string {
  if (channel === FEISHU_CHANNEL) return '回复会直接发到飞书…'
  if (channel === WEB_CHANNEL) return '回复会记入这条网页会话…'
  return '回复会记入这条会话…'
}

/** 回复按钮：飞书「发送到飞书」，其余渠道只说「记入会话」（AC10）。 */
export function replyActionLabel(channel: string): string {
  return channel === FEISHU_CHANNEL ? '发送到飞书' : '记入会话'
}

/**
 * 回复成功后的回执（AC11）。
 *
 * <p>网页会话不得声称已送达访客：`ChannelInboxController.reply` 对非飞书渠道只
 * `recordAgentReply`，访客端没有推送通道。这里如实写成「只记入会话 + 暂不会实时收到」。
 */
export function replyNote(channel: string): string {
  if (channel === FEISHU_CHANNEL) return '已发送到飞书'
  if (channel === WEB_CHANNEL) return '已记入会话；网页访客暂时不会实时收到'
  return '已记入会话；该渠道访客暂时不会实时收到'
}

/**
 * 接管 / 释放回执（B10-A）：如实反映接入通知是否真的发出。
 *
 * <p>`ChannelInboxController.takeover` / `release` 的响应带 `noticeSent`：非飞书渠道直接
 * 返回 `false`，飞书发送异常也返回 `false`。此前工作台只看 HTTP 2xx 就写「已接管会话」，
 * 网页会话（或飞书发送失败）时等于替一次没有发生的投递作证。
 *
 * <p>只有飞书 + 明确的 `false` 才追加「未收到」；`true`、`undefined`（旧部署无此字段）与
 * 其它渠道都保持原文案，避免网页会话被误标成通知失败。
 */
export function handoffNote(
  channel: string,
  action: 'takeover' | 'release',
  noticeSent: boolean | undefined,
): string {
  const base = action === 'takeover' ? '已接管会话' : '已释放回智能助手'
  if (channel === FEISHU_CHANNEL && noticeSent === false) {
    return action === 'takeover'
      ? '已接管会话，但买家未收到接入通知'
      : '已释放回智能助手，但买家未收到通知'
  }
  return base
}

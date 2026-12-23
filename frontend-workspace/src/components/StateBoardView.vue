<script setup lang="ts">
/**
 * 状态板（item 262 契约第 8 页，一板两态）。
 *
 * <p>一块 1280×800 画板同时实跑两种状态：
 * - 左半：买家登录门（真实调用 `/auth/demo-login` 与 `/auth/login`，进入 `/buyer/`）；
 * - 右半：坐席无权拒绝态（暖墨外壳缩略 + 真实 `operations/summary` 403 结果）。
 *
 * <p>不是静态 mock：左半按钮真的走买家登录 API，右半拒绝卡显示的是根组件拿到的
 * 真实 HTTP 状态与后端错误码。演示数据只在本地隔离栈，本页不写入生产数据。
 */
import { ref } from 'vue'
import type { Capability } from '../api'
import { demoLogin, describe, login } from '../api'
import type { WorkspaceView } from '../lib/ui'
import SideNav from './SideNav.vue'

defineProps<{
  /** 根组件真实调用 `operations/summary` 得到的响应；null 表示尚未完成实测。 */
  denial?: { status: number; code: string; message: string } | null
  checking?: boolean
}>()

const BUYER_SESSION_KEY = 'shoppilot.buyer.session'
const WORKSPACE_SESSION_KEY = 'shoppilot.session'
const BOARD_CAPABILITIES: Capability[] = [
  'tickets',
  'conversations',
  'refunds',
  'knowledge',
  'quality',
  'channels',
  'operations',
  'staff',
]

const tenant = ref('T001')
const username = ref('')
const password = ref('')
const demoLoading = ref(false)
const loginLoading = ref(false)
const gateError = ref('')

function enterBuyer(session: unknown) {
  sessionStorage.setItem(BUYER_SESSION_KEY, JSON.stringify(session))
  window.location.assign(`/buyer/?store=${encodeURIComponent(tenant.value.trim() || 'T001')}`)
}

async function enterAsDemoBuyer() {
  if (demoLoading.value) return
  gateError.value = ''
  demoLoading.value = true
  const result = await demoLogin(tenant.value.trim() || 'T001', 'buyer')
  demoLoading.value = false
  if (result.status !== 200) {
    gateError.value = result.status === 404
      ? '当前部署不提供一键体验登录，请用买家账号登录'
      : describe(result, '')
    return
  }
  enterBuyer(result.body)
}

async function submitBuyerLogin() {
  if (loginLoading.value) return
  gateError.value = ''
  loginLoading.value = true
  const result = await login(tenant.value.trim() || 'T001', username.value.trim(), password.value)
  loginLoading.value = false
  if (result.status !== 200) {
    gateError.value = describe(result, '')
    return
  }
  enterBuyer(result.body)
}

function backToQueue() {
  window.location.assign('/workspace/?view=queue')
}

function switchAccount() {
  sessionStorage.removeItem(WORKSPACE_SESSION_KEY)
  window.location.assign('/workspace/')
}

function openFromBoard(next: WorkspaceView) {
  if (next === 'operations') return
  window.location.assign(`/workspace/?view=${encodeURIComponent(next)}`)
}
</script>

<template>
  <div class="state-board">
    <header class="board-head">
      <h1>状态板</h1>
      <span class="board-sub">买家登录门 · 坐席无权拒绝态</span>
      <span class="demo-chip">演示数据</span>
    </header>

    <div class="board-grid">
      <section class="gate-card" aria-label="买家登录门">
        <header class="gate-brand">
          <span class="gate-mark">AC</span>
          <div>
            <strong>买家服务</strong>
            <span class="online-chip">本店客服在线</span>
          </div>
        </header>

        <h2>订单、政策与售后，<br />在同一条对话里说清楚</h2>
        <p class="lede">
          政策咨询、订单核验与售后办理在同一条对话里完成。需要转人工时直接转，
          并留下一个可追踪的工单号。
        </p>
        <p class="verify-line">办理类问题先核验归属</p>

        <button class="primary demo-btn" type="button" :disabled="demoLoading" @click="enterAsDemoBuyer">
          {{ demoLoading ? '正在进入…' : '一键体验买家' }}
        </button>
        <p class="demo-note">演示档可一键进入；正式部署请用买家账号登录。</p>
        <p v-if="gateError" class="gate-error" role="alert">{{ gateError }}</p>

        <div class="divider"></div>

        <form class="login" @submit.prevent="submitBuyerLogin">
          <h3>用买家账号登录</h3>
          <label>
            买家账号
            <input v-model="username" type="text" autocomplete="username" placeholder="例如 buyer" />
          </label>
          <label>
            口令
            <input v-model="password" type="password" autocomplete="current-password" placeholder="演示口令见 .env" />
          </label>
          <button class="login-btn" type="submit" :disabled="loginLoading || !username.trim() || !password">
            {{ loginLoading ? '登录中…' : '登录' }}
          </button>
          <p class="scope-note">登录后可查看订单、工单进度与历史对话 · 店铺 {{ tenant }}</p>
        </form>
      </section>

      <section class="board-shell" aria-label="坐席无权拒绝态">
        <header class="mini-top">
          <strong>Aftercare · 坐席工作台</strong>
          <span class="mini-tenant">坐席 · 店铺 {{ tenant }}</span>
        </header>
        <div class="mini-body">
          <SideNav
            view="operations"
            :ticket-count="0"
            :unread="0"
            :refund-count="0"
            :knowledge-count="0"
            :tenant-id="tenant"
            :capabilities="BOARD_CAPABILITIES"
            role="AGENT"
            :refresh-seconds="40"
            @select="openFromBoard"
          />
          <div class="mini-main">
            <div class="denied-card" role="alert">
              <span class="denied-mark" aria-hidden="true">!</span>
              <h2>这个账号不能访问「运营」</h2>
              <p>
                入口按后端 capabilities 渲染，真正的边界在后端校验。需要该视图权限时，请联系店铺管理员开通。
              </p>
              <p v-if="checking" class="denied-proof is-pending">正在向后端实测坐席能力边界…</p>
              <p v-else-if="denial" class="denied-proof" :data-status="denial.status">
                后端实测：HTTP {{ denial.status }}<template v-if="denial.code"> · {{ denial.code }}</template>
                <template v-if="denial.message"> · {{ denial.message }}</template>
              </p>
              <p v-else class="denied-proof is-pending">尚未取得后端拒绝回执。</p>
              <div class="denied-actions">
                <button class="primary" type="button" @click="backToQueue">返回工单队列</button>
                <button class="ghost" type="button" @click="switchAccount">换账号</button>
              </div>
            </div>
            <p class="denied-note">买家的 403 与坐席的 403 不是同一句话。</p>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.state-board {
  box-sizing: border-box;
  height: 100dvh;
  min-height: 640px;
  padding: 14px 30px 18px;
  display: grid;
  grid-template-rows: auto minmax(0, 1fr);
  gap: 12px;
  background: var(--bg);
  overflow: hidden;
}
.board-head { display: flex; align-items: center; gap: 14px; min-width: 0; }
.board-head h1 { margin: 0; font-family: var(--serif); font-size: 22px; font-weight: 600; line-height: 1.2; }
.board-sub { color: var(--ink-3); font-size: 13px; }
.demo-chip {
  margin-left: auto;
  padding: 2px 12px;
  border: 1px solid var(--line);
  border-radius: var(--radius-full);
  background: var(--panel);
  color: var(--ink-2);
  font-size: 11px;
  white-space: nowrap;
}
.board-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 20px;
  min-height: 0;
}

/* 左半：买家登录门 */
.gate-card {
  box-sizing: border-box;
  height: 100%;
  overflow: auto;
  padding: 24px 30px 20px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  box-shadow: var(--shadow-1);
}
.gate-brand { display: flex; align-items: center; gap: 12px; margin-bottom: 16px; }
.gate-mark {
  width: 36px;
  height: 36px;
  border-radius: 9px;
  background: var(--teal);
  color: #fff;
  display: grid;
  place-items: center;
  font-size: 13px;
  font-weight: 700;
  letter-spacing: .3px;
}
.gate-brand strong { display: block; font-size: 14px; line-height: 1.25; }
.online-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  margin-top: 3px;
  padding: 1px 8px;
  border-radius: var(--radius-full);
  background: var(--teal-soft);
  border: 1px solid var(--teal-line);
  color: var(--teal-ink);
  font-size: 10px;
}
.online-chip::before { content: ''; width: 5px; height: 5px; border-radius: 50%; background: var(--teal); }
.gate-card h2 {
  margin: 0 0 8px;
  font-family: var(--serif);
  font-size: 27px;
  font-weight: 600;
  line-height: 1.32;
  letter-spacing: -.01em;
}
.lede { margin: 0 0 8px; color: var(--ink-2); font-size: 12px; line-height: 1.65; }
.verify-line { margin: 0 0 12px; color: var(--teal); font-size: 12px; font-weight: 600; }
.demo-btn { width: 100%; min-height: 38px; font-size: 13px; }
.demo-note { margin: 6px 0 0; text-align: center; color: var(--ink-3); font-size: 11px; }
.gate-error {
  margin: 6px 0 0;
  padding: 5px 8px;
  border-radius: var(--radius-md);
  background: var(--rose-soft);
  color: var(--rose);
  font-size: 11px;
  line-height: 1.45;
}
.divider { height: 1px; background: var(--line); margin: 12px 0; }
.login { display: grid; gap: 8px; }
.login h3 { margin: 0; font-size: 13px; }
.login label { display: grid; gap: 4px; color: var(--ink-2); font-size: 12px; }
.login input { width: 100%; box-sizing: border-box; min-height: 36px; }
.login-btn {
  min-height: 38px;
  margin-top: 4px;
  background: var(--ink);
  border-color: var(--ink);
  color: #fff;
}
.login-btn:hover:not(:disabled) { background: var(--chrome); border-color: var(--chrome); }
.scope-note { margin: 0; text-align: center; color: var(--ink-3); font-size: 11px; }

/* 右半：暖墨外壳缩略 + 真实 403 */
.board-shell {
  box-sizing: border-box;
  height: 100%;
  min-height: 0;
  display: grid;
  grid-template-rows: 46px minmax(0, 1fr);
  border: 1px solid var(--chrome);
  border-radius: var(--radius-panel);
  overflow: hidden;
  background: var(--panel);
  box-shadow: var(--shadow-1);
}
.mini-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 16px;
  background: var(--chrome);
  color: var(--chrome-ink);
}
.mini-top strong { font-size: 13px; font-weight: 600; }
.mini-tenant {
  padding: 3px 12px;
  border-radius: var(--radius-full);
  background: var(--chrome-2);
  border: 1px solid var(--chrome-line);
  color: var(--chrome-ink);
  font-size: 11px;
}
.mini-body {
  display: grid;
  grid-template-columns: 176px minmax(0, 1fr);
  min-height: 0;
}
.mini-main {
  min-width: 0;
  min-height: 0;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 18px;
  padding: 16px;
  background: var(--panel);
}
.denied-card {
  width: min(330px, 100%);
  box-sizing: border-box;
  padding: 26px 24px 22px;
  text-align: center;
  display: grid;
  gap: 10px;
  justify-items: center;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  box-shadow: var(--shadow-1);
}
.denied-mark {
  width: 34px;
  height: 34px;
  display: grid;
  place-items: center;
  border-radius: 50%;
  background: var(--rose-soft);
  color: var(--rose);
  font-size: 18px;
  font-weight: 700;
}
.denied-card h2 {
  margin: 0;
  font-family: var(--serif);
  font-size: 20px;
  font-weight: 600;
  line-height: 1.3;
}
.denied-card p { margin: 0; color: var(--ink-2); line-height: 1.6; font-size: 12px; }
.denied-proof {
  padding: 4px 8px;
  border-radius: var(--radius-md);
  background: var(--panel-2);
  color: var(--ink-3);
  font-size: 11px;
  overflow-wrap: anywhere;
}
.denied-proof.is-pending { color: var(--amber-ink); background: var(--amber-soft); }
.denied-actions { display: grid; width: 100%; gap: 8px; margin-top: 6px; }
.denied-actions button { width: 100%; min-height: 36px; }
.denied-note { color: var(--ink-3); font-size: 12px; text-align: center; margin: 0; }

/* 外壳缩略里复用 SideNav，但按样板压紧；正常坐席台不受影响。 */
.board-shell :deep(.side-nav) {
  height: 100%;
  grid-template-columns: 1fr;
  align-items: stretch;
  border-right: 1px solid var(--chrome-line);
  border-bottom: none;
  padding: 14px 8px 12px;
  gap: 1px;
  background: var(--chrome);
}
.board-shell :deep(.side-nav .nav-title) {
  display: block;
  margin: 0 8px 6px;
  font-size: 11px;
}
.board-shell :deep(.side-nav .nav-title-2),
.board-shell :deep(.side-nav .nav-title-3) { margin-top: 12px; }
.board-shell :deep(.side-nav .nav-item) {
  justify-content: space-between;
  min-height: 30px;
  padding: 6px 8px;
  font-size: 12px;
}
.board-shell :deep(.side-nav .nav-item.active) { box-shadow: inset 2px 0 0 var(--teal); }
.board-shell :deep(.side-nav .nav-item em) { display: none; }
.board-shell :deep(.side-nav .nav-foot) {
  display: grid;
  margin-top: 14px;
  padding: 10px 8px 0;
}
.board-shell :deep(.side-nav .nav-foot strong),
.board-shell :deep(.side-nav .nav-foot span) { font-size: 11px; }
.board-shell :deep(.side-nav .nav-foot small) { margin-top: 8px; font-size: 10px; }

@media (max-width: 960px) {
  .state-board { height: auto; min-height: 100dvh; overflow: visible; padding: 16px; }
  .board-grid { grid-template-columns: 1fr; }
  .gate-card, .board-shell { height: auto; }
  .board-shell { min-height: 560px; }
}
</style>

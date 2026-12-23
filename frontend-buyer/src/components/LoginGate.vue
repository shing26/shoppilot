<script setup lang="ts">
/**
 * 未登录的入口（round44 票 188 从 `App.vue` 拆出）。
 *
 * <p>表单字段用 `defineModel` 双向绑定，**状态仍归 `App.vue`**：登录流程、错误文案、
 * 演示入口的回退顺序都在根组件里，这一层只负责把它画出来。
 */
const username = defineModel<string>('username', { required: true })
const password = defineModel<string>('password', { required: true })
const showLogin = defineModel<boolean>('showLogin', { required: true })

defineProps<{
  storeLabel: string
  demoLoading: boolean
  hasStoreCode: boolean
  autoGuest: boolean
  guestError: string
  loginError: string
}>()

const emit = defineEmits<{ demoEnter: []; submit: [] }>()
</script>

<template>
  <section class="gate-card">
    <header class="gate-brand">
      <span class="gate-mark">AC</span>
      <div>
        <strong>买家服务</strong>
        <span class="online-chip">本店客服在线</span>
      </div>
    </header>

    <h1>订单、政策与售后，<br />在同一条对话里说清楚</h1>
    <p class="lede">
      政策咨询、订单核验与售后办理在同一条对话里完成。需要转人工时直接转，
      并留下一个可追踪的工单号。
    </p>
    <p class="verify-line">办理类问题先核验归属</p>

    <button class="primary demo-btn" type="button" :disabled="demoLoading || !hasStoreCode" @click="emit('demoEnter')">
      {{ demoLoading ? '正在进入…' : '一键体验买家' }}
    </button>
    <p class="demo-note">演示档可一键进入；正式部署请用买家账号登录。</p>

    <p v-if="!hasStoreCode" class="err">
      缺少店铺码：请通过店铺链接进入（例如 <span class="mono">/buyer/?store=T001</span>）
    </p>
    <p v-else-if="guestError" class="err">{{ guestError }}</p>
    <p v-else-if="autoGuest && !showLogin" class="fine">正在为你进入店铺…</p>

    <div class="divider"></div>

    <button v-if="!showLogin" class="ghost reveal-btn" type="button" @click="showLogin = true">
      用买家账号登录
    </button>
    <form v-if="showLogin" class="login" @submit.prevent="emit('submit')">
      <h2>用买家账号登录</h2>
      <label>买家账号
        <input v-model="username" type="text" autocomplete="username" placeholder="例如 buyer" />
      </label>
      <label>口令
        <input v-model="password" type="password" autocomplete="current-password" placeholder="演示口令见 .env" />
      </label>
      <button class="primary login-btn" type="submit" :disabled="!hasStoreCode || !username.trim() || !password">登录</button>
      <p v-if="loginError" class="err">{{ loginError }}</p>
      <p class="scope-note">登录后可查看订单、工单进度与历史对话 · 店铺 {{ storeLabel }}</p>
    </form>
  </section>
</template>

<style scoped>
.gate-card {
  box-sizing: border-box;
  width: min(600px, 100%);
  margin: 22px auto;
  padding: 32px 34px 30px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  box-shadow: var(--shadow-1);
}
.gate-brand { display: flex; align-items: center; gap: 12px; margin-bottom: 26px; }
.gate-mark {
  width: 36px; height: 36px; border-radius: 9px;
  background: var(--teal); color: #fff;
  display: grid; place-items: center;
  font-size: 13px; font-weight: 700; letter-spacing: .3px;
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
.gate-card h1 {
  margin: 0 0 12px;
  font-family: var(--serif);
  font-size: 28px;
  font-weight: 600;
  line-height: 1.4;
  letter-spacing: -.01em;
}
.lede { margin: 0 0 12px; color: var(--ink-2); font-size: 13px; line-height: 1.7; }
.verify-line { margin: 0 0 18px; color: var(--teal); font-size: 12px; font-weight: 600; }
.demo-btn { width: 100%; min-height: 40px; font-size: 13px; }
.demo-note { margin: 8px 0 20px; text-align: center; color: var(--ink-3); font-size: 11px; }
.divider { height: 1px; background: var(--line); margin: 20px 0 18px; }
.reveal-btn { width: 100%; min-height: 38px; margin-top: 8px; }
.login { display: grid; gap: 12px; }
.login h2 { margin: 0 0 2px; font-size: 14px; }
.login label { display: grid; gap: 5px; color: var(--ink-2); font-size: 12px; }
.login input { width: 100%; box-sizing: border-box; min-height: 38px; }
.login-btn {
  min-height: 42px;
  margin-top: 8px;
  background: var(--ink);
  border-color: var(--ink);
  color: #fff;
}
.login-btn:hover:not(:disabled) { background: var(--chrome); border-color: var(--chrome); }
.scope-note { margin: 2px 0 0; text-align: center; color: var(--ink-3); font-size: 11px; }
.fine { margin: 0; }

@media (max-width: 640px) {
  .gate-card { margin: 12px 0; padding: 24px 20px; }
  .gate-card h1 { font-size: 24px; }
}
</style>

<script setup lang="ts">
/**
 * B15-SP / D3：用一次性邀请码设置口令并激活。
 * 邀请码与口令只经内存提交，不写 localStorage；激活成功后不自动登录。
 */
import { ref } from 'vue'
import { activateAccount, messageOf } from '../api'

const tenantId = ref('')
const username = ref('')
const code = ref('')
const password = ref('')
const busy = ref(false)
const notice = ref('')
const error = ref('')

async function onActivate() {
  if (busy.value) return
  busy.value = true; notice.value = ''; error.value = ''
  try {
    const res = await activateAccount(tenantId.value.trim(), username.value.trim(), code.value.trim(), password.value)
    if (res.status === 200) {
      notice.value = '账号已激活，请用账号口令登录。'
      username.value = ''; code.value = ''; password.value = ''
    } else {
      error.value = (messageOf(res.body) ?? '激活失败')
    }
  } finally { busy.value = false }
}
</script>

<template>
  <section class="activate-view">
    <h2>激活账号</h2>
    <p class="hint">一次性邀请码由管理员下发；口令不会写进日志，激活后请用账号口令登录。</p>
    <form @submit.prevent="onActivate">
      <label>店铺号<input v-model="tenantId" type="text" required></label>
      <label>用户名<input v-model="username" type="text" required></label>
      <label>邀请码<input v-model="code" type="text" required></label>
      <label>新口令<input v-model="password" type="password" required minlength="8"></label>
      <button type="submit" :disabled="busy">激活</button>
    </form>
    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <p v-if="error" class="err" role="alert">{{ error }}</p>
  </section>
</template>

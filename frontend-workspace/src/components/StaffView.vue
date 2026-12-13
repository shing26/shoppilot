<script setup lang="ts">
/**
 * B15-SP / D3：员工列表与建坐席。
 * 只展示列表、发起建坐席与重发邀请码；一次性明文邀请码只在本次响应里显示一次。
 */
import { ref } from 'vue'
import type { Session } from '../api'
import { createStaff, messageOf, reissueActivation } from '../api'
import type { ActivationTicket, StaffAccount } from '../types'

const props = defineProps<{ session: Session; staff: StaffAccount[]; loading: boolean; error: string }>()
const emit = defineEmits<{ refresh: [] }>()

const username = ref('')
const displayName = ref('')
const busy = ref(false)
const notice = ref('')
const ticket = ref<ActivationTicket | null>(null)

async function onCreate() {
  if (!username.value.trim() || busy.value) return
  busy.value = true; notice.value = ''; ticket.value = null
  try {
    const res = await createStaff(props.session, username.value.trim(), displayName.value.trim())
    if (res.status !== 200 && res.status !== 201) { notice.value = (messageOf(res.body) ?? '创建失败'); return }
    // 建坐席响应不返回邀请码；引导管理员用重发按钮领取第一枚码。
    username.value = ''; displayName.value = ''
    emit('refresh')
    notice.value = '已创建坐席账号，请点该行的「重发邀请码」发送首次邀请。'
  } finally { busy.value = false }
}

async function onReissue(account: StaffAccount) {
  if (busy.value) return
  busy.value = true; notice.value = ''; ticket.value = null
  try {
    const res = await reissueActivation(props.session, account.id)
    if (res.status !== 200) { notice.value = (messageOf(res.body) ?? '重发失败'); return }
    ticket.value = res.body as ActivationTicket
    notice.value = '新邀请码已生成，仅显示这一次。'
  } finally { busy.value = false }
}
</script>

<template>
  <section class="staff-view">
    <header><h2>员工与坐席</h2><button type="button" :disabled="loading" @click="emit('refresh')">刷新</button></header>
    <p v-if="error" class="err" role="alert">{{ error }}</p>

    <form class="create-form" @submit.prevent="onCreate">
      <label>用户名<input v-model="username" type="text" required maxlength="64"></label>
      <label>显示名<input v-model="displayName" type="text" maxlength="64"></label>
      <button type="submit" :disabled="busy || !username.trim()">建坐席</button>
    </form>

    <p v-if="notice" class="notice" role="status">{{ notice }}</p>
    <div v-if="ticket" class="ticket" role="status">
      <strong>{{ ticket.username }}</strong>
      <code>{{ ticket.code }}</code>
      <span>有效期至 {{ ticket.expiresAt }}</span>
    </div>

    <table v-if="staff.length" class="staff-table">
      <thead><tr><th>账号</th><th>角色</th><th>状态</th><th></th></tr></thead>
      <tbody>
        <tr v-for="account in staff" :key="account.id">
          <td>{{ account.displayName || account.username }} <small>{{ account.username }}</small></td>
          <td>{{ account.role }}</td>
          <td>{{ account.pendingActivation ? '待激活' : account.active ? '已启用' : '停用' }}</td>
          <td><button type="button" :disabled="busy" @click="onReissue(account)">重发邀请码</button></td>
        </tr>
      </tbody>
    </table>
    <p v-else-if="!loading" class="empty">暂无员工账号。</p>
  </section>
</template>

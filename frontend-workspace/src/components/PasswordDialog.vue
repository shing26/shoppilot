<script setup lang="ts">
/**
 * 改密入口（round56 票 224 / ADR 0086）。
 *
 * <p>账号由服务端从已验签令牌取；页面不提供账号输入框。成功后当前会话立即回到登录卡，
 * 因为服务端已经撤销全部 refresh。
 */
import { onMounted, onUnmounted, ref } from 'vue'
import { changePassword, describePasswordChange, trapDialogFocus } from 'frontend-shared'

const props = defineProps<{ token: string }>()
const emit = defineEmits<{ close: []; changed: [] }>()

const current = ref('')
const next = ref('')
const confirm = ref('')
const busy = ref(false)
const error = ref('')

// 与退款/结单框共用同一套键盘礼让（round46 票 193）：Esc 关闭、Tab 圈定、打开时焦点落在
// 第一个口令输入框、关闭后还给打开它的控件。保存进行中不关闭——请求在途时界面不能消失。
const panel = ref<HTMLElement | null>(null)
let release: (() => void) | null = null

function requestClose() {
  if (busy.value) return
  emit('close')
}

onMounted(() => {
  if (panel.value) release = trapDialogFocus(panel.value, requestClose)
})
onUnmounted(() => {
  release?.()
  release = null
})

async function submit() {
  error.value = ''
  if (next.value.length < 8) {
    error.value = '新口令至少 8 位'
    return
  }
  if (next.value !== confirm.value) {
    error.value = '两次输入的新口令不一致'
    return
  }
  busy.value = true
  try {
    const result = await changePassword(props.token, current.value, next.value)
    if (result.status >= 200 && result.status < 300) {
      emit('changed')
      return
    }
    error.value = describePasswordChange(result)
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <div class="scrim" role="presentation" @click.self="requestClose">
    <form
      ref="panel"
      class="dialog"
      role="dialog"
      aria-modal="true"
      aria-labelledby="ws-pwd-title"
      tabindex="-1"
      @submit.prevent="submit"
    >
      <p class="eyebrow">账号安全</p>
      <h2 id="ws-pwd-title">修改登录口令</h2>
      <p class="lede">修改成功后，其他设备上的登录会失效，需要用新口令重新登录。</p>
      <label>当前口令
        <input v-model="current" name="current-password" type="password" autocomplete="current-password" required />
      </label>
      <label>新口令
        <input v-model="next" name="new-password" type="password" autocomplete="new-password" required />
      </label>
      <label>再次输入新口令
        <input v-model="confirm" name="confirm-password" type="password" autocomplete="new-password" required />
      </label>
      <p v-if="error" class="err" role="alert">{{ error }}</p>
      <div class="dialog-actions">
        <button class="ghost" type="button" :disabled="busy" @click="requestClose">取消</button>
        <button class="primary" type="submit" :disabled="busy || !current || !next">
          {{ busy ? '正在保存…' : '保存新口令' }}
        </button>
      </div>
    </form>
  </div>
</template>

<style scoped>
.lede { margin: 0 0 4px; color: var(--ink-2); font-size: 13px; line-height: 1.6; }
label { display: grid; gap: 6px; margin-top: 12px; font-size: 13px; color: var(--ink-2); }
input { min-height: 40px; padding: 0 12px; box-sizing: border-box; }
.err { margin: 12px 0 0; color: var(--rose); font-size: 13px; }
</style>

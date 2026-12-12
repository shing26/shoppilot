<script setup lang="ts">
/**
 * 修订发布/驳回的二次确认框（B13）。
 *
 * <p>这两个动作都是单向终态：发布后不可撤销，驳回同样不能重开，改稿只能另附一稿。
 * 所以按钮不能再直接打 API——先把「不可逆」和「发布即生效」摆在框里，确认后才提交。
 * 键盘礼让复用 `ResolveDialog` 同构的 `trapDialogFocus`，不用浏览器原生 `confirm`。
 */
import { onMounted, onUnmounted, ref } from 'vue'
import { trapDialogFocus } from 'frontend-shared'

defineProps<{
  kind: 'publish' | 'reject'
  revisionId: string
  inFlight: boolean
  error: string
}>()

const emit = defineEmits<{ close: []; confirm: [] }>()

// Esc / 焦点陷阱 / 焦点回还：与 ResolveDialog、RefundDialog 同一份行为（round46 票 193）。
const panel = ref<HTMLElement | null>(null)
let release: (() => void) | null = null
onMounted(() => {
  if (panel.value) release = trapDialogFocus(panel.value, () => emit('close'))
})
onUnmounted(() => {
  release?.()
  release = null
})
</script>

<template>
  <div class="scrim" @click.self="emit('close')">
    <section
      ref="panel"
      class="dialog"
      role="dialog"
      aria-modal="true"
      aria-labelledby="revision-confirm-title"
      tabindex="-1"
    >
      <h2 id="revision-confirm-title">{{ kind === 'publish' ? '发布修订' : '驳回修订' }}</h2>
      <p class="dialog-sub">修订 <span class="mono">{{ revisionId }}</span></p>
      <p v-if="kind === 'publish'" class="dialog-warn">
        发布后不可撤销；确认后网关会写入检索索引并推进纪元，通常几秒内生效。
        写失败会标「失败，可重试」，不影响当前纪元。
      </p>
      <p v-else class="dialog-warn">
        驳回是终态，这一版不会进语料；改稿需另附一稿。
      </p>
      <p v-if="error" class="err">{{ error }}</p>
      <div class="dialog-actions">
        <button class="ghost" type="button" :disabled="inFlight" @click="emit('close')">取消</button>
        <button class="primary" type="button" :disabled="inFlight" @click="emit('confirm')">
          {{ inFlight ? '提交中…' : (kind === 'publish' ? '确认发布' : '确认驳回') }}
        </button>
      </div>
    </section>
  </div>
</template>

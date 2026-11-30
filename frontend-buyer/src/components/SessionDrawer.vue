<script setup lang="ts">
/**
 * 会话详情抽屉：把原先常驻在聊天头/侧栏的会话号收进按需打开的面板。
 *
 * <p>只读展示，不带任何请求；焦点陷阱与 Esc 关闭复用共享层，与工单抽屉同一形态。
 */
import { onMounted, onUnmounted, ref } from 'vue'
import { trapDialogFocus } from 'frontend-shared'

defineProps<{
  conversationId: string
  buyerName: string
  storeLabel: string
}>()

const emit = defineEmits<{ close: [] }>()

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
  <div class="drawer-mask" @click.self="emit('close')">
    <aside ref="panel" class="drawer" role="dialog" aria-modal="true" aria-label="会话详情" tabindex="-1">
      <header class="drawer-head">
        <div>
          <p class="eyebrow">会话详情</p>
          <h2>本次会话</h2>
        </div>
        <button class="link" type="button" @click="emit('close')">关闭</button>
      </header>

      <dl class="detail-grid">
        <div class="wide"><dt>会话号</dt><dd class="mono">{{ conversationId || '提问后生成' }}</dd></div>
        <div><dt>买家</dt><dd>{{ buyerName || '未登录' }}</dd></div>
        <div><dt>所属店铺</dt><dd>{{ storeLabel }}</dd></div>
      </dl>

      <p class="note">需要核对本次处理过程时，把这个会话号提供给客服即可；它不代表订单号。</p>
      <p class="note">每次回答引用的条款直接附在回答下面，不必在这里翻找。</p>
    </aside>
  </div>
</template>

<style scoped>
.drawer-mask {
  position: fixed; inset: 0; z-index: 50;
  display: flex; justify-content: flex-end;
  background: rgba(20, 22, 26, 0.36);
}
.drawer {
  width: min(460px, 100%); height: 100%; overflow-y: auto;
  box-sizing: border-box; padding: 22px;
  background: var(--panel); box-shadow: -12px 0 40px rgba(16, 24, 40, 0.16);
  border-left: 1px solid var(--line);
}
.drawer-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; }
.drawer-head h2 { margin: 2px 0 0; font-size: 16px; }
.detail-grid { display: grid; grid-template-columns: 1fr; gap: 14px; margin: 20px 0; }
.detail-grid div { min-width: 0; }
.detail-grid dt { color: var(--ink-3); font-size: 12px; }
.detail-grid dd { margin: 3px 0 0; font-size: 13px; overflow-wrap: anywhere; }
.note { color: var(--ink-2); font-size: 13px; line-height: 1.6; margin: 0 0 10px; }

@media (max-width: 640px) {
  .drawer { padding: 18px; }
  .drawer-head .link { min-height: 40px; display: inline-flex; align-items: center; padding: 0 10px; }
}
</style>

<script lang="ts">
/**
 * 工作台统一反馈层（S1）。
 *
 * <p>视图只发动作与事件，成功/失败文案统一由 `App.vue` 收进这里：固定在视口内，
 * 成功 5s 自动消退，错误留到用户关闭或下一次动作。角色按语气区分：
 * 成功 `status`（礼貌播报），失败 `alert`（立即播报）。
 */
export type FeedbackTone = 'success' | 'error'

export interface FeedbackNotice {
  /** 同一来源复用同一个 id：新文案覆盖旧文案，不会堆出两条。 */
  id: string
  tone: FeedbackTone
  message: string
}

/** AC2：成功 4–6s 自动消退；取中间值，避免过快看不清。 */
export const SUCCESS_DISMISS_MS = 5000

export function roleOf(tone: FeedbackTone): 'status' | 'alert' {
  return tone === 'error' ? 'alert' : 'status'
}

export interface DismissScheduler {
  /** 按当前列表校准计时器：只有成功排期，错误不排期。 */
  sync(items: FeedbackNotice[]): void
  /** 关闭按钮与自动消退共用这条路径。 */
  dismiss(id: string): void
  dispose(): void
}

export function createDismissScheduler(
  onDismiss: (id: string) => void,
  durationMs: number = SUCCESS_DISMISS_MS,
): DismissScheduler {
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  return {
    sync(items) {
      const successes = new Set(
        items.filter((item) => item.tone === 'success').map((item) => item.id),
      )
      for (const [id, timer] of timers) {
        if (!successes.has(id)) {
          clearTimeout(timer)
          timers.delete(id)
        }
      }
      for (const id of successes) {
        if (timers.has(id)) continue
        timers.set(id, setTimeout(() => {
          timers.delete(id)
          onDismiss(id)
        }, durationMs))
      }
    },
    dismiss(id) {
      const timer = timers.get(id)
      if (timer) {
        clearTimeout(timer)
        timers.delete(id)
      }
      onDismiss(id)
    },
    dispose() {
      for (const timer of timers.values()) clearTimeout(timer)
      timers.clear()
    },
  }
}
</script>

<script setup lang="ts">
import { onBeforeUnmount, watch } from 'vue'

const props = withDefaults(defineProps<{
  items: FeedbackNotice[]
  durationMs?: number
}>(), {
  durationMs: SUCCESS_DISMISS_MS,
})

const emit = defineEmits<{ dismiss: [id: string] }>()

const scheduler = createDismissScheduler((id) => emit('dismiss', id), props.durationMs)

/**
 * 只为成功挂计时器；错误不排期。
 * 同一 id 的文案更新不重置计时，避免连续刷新把提示永久留住。
 */
watch(
  () => props.items,
  (items) => scheduler.sync(items),
  { deep: true, immediate: true },
)

onBeforeUnmount(() => scheduler.dispose())
</script>

<template>
  <div class="feedback-layer">
    <div
      v-for="item in items"
      :key="item.id"
      class="feedback"
      :class="item.tone"
      :role="roleOf(item.tone)"
      aria-atomic="true"
    >
      <p class="feedback-text">{{ item.message }}</p>
      <button
        class="feedback-close"
        type="button"
        aria-label="关闭这条提示"
        @click="scheduler.dismiss(item.id)"
      >×</button>
    </div>
  </div>
</template>

<style scoped>
.feedback-layer {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 40;
  display: grid;
  gap: 10px;
  width: min(380px, calc(100vw - 32px));
  pointer-events: none;
}

.feedback {
  pointer-events: auto;
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 12px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-left: 3px solid var(--green);
  border-radius: var(--radius-md);
  box-shadow: var(--shadow-3);
  color: var(--ink);
  font-size: 13px;
}

.feedback.error {
  border-left-color: var(--rose);
}

.feedback-text {
  flex: 1;
  margin: 0;
  line-height: var(--leading-base);
  overflow-wrap: anywhere;
}

.feedback-close {
  flex: none;
  border: none;
  background: none;
  color: var(--ink-3);
  cursor: pointer;
  font-size: 16px;
  line-height: 1;
  padding: 0 2px;
}

.feedback-close:hover {
  color: var(--ink);
}

@media (max-width: 640px) {
  .feedback-layer {
    right: 12px;
    bottom: 12px;
    width: calc(100vw - 24px);
  }

  .feedback-close {
    min-width: 32px;
    min-height: 32px;
  }
}
</style>

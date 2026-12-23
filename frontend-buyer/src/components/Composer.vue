<script setup lang="ts">
/** 输入框与发送/停止（round44 票 188 从 `App.vue` 拆出）。 */
const query = defineModel<string>('query', { required: true })

defineProps<{ asking: boolean }>()

const emit = defineEmits<{ submit: []; stop: [] }>()

/**
 * 回车发送，但**输入法组合中的回车不算**（round46 票 192）。
 *
 * <p>中文/日文输入法用回车确认候选词，`keyup.enter` 在那时也会触发——用户只是想选词，
 * 消息却已经飞出去了。`isComposing` 是标准信号，keyCode 229 补老浏览器。
 */
function onEnter(event: KeyboardEvent) {
  if (event.isComposing || event.keyCode === 229) return
  emit('submit')
}
</script>

<template>
  <section class="composer">
    <div class="composer-head">
      <strong>描述你的问题</strong>
      <span>会先核验订单归属，再办理</span>
    </div>
    <div class="composer-box">
      <input
        v-model="query"
        type="text"
        placeholder="输入问题，例如：订单 90001 到哪了"
        aria-label="输入问题"
        @keydown.enter="onEnter"
      />
      <button v-if="asking" class="stop" type="button" @click="emit('stop')">停止</button>
      <button v-else class="primary" type="button" :disabled="!query.trim()" @click="emit('submit')">发送</button>
    </div>
    <p class="composer-hint">Enter 发送 · 回答基于店铺政策与订单数据，办理前会核验归属</p>
  </section>
</template>

<style scoped>
.composer {
  flex: none;
  padding: 10px 12px;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
}
.composer-head, .composer-hint { display: none; }
.composer-box { display: flex; gap: 10px; align-items: center; }
.composer input {
  flex: 1;
  min-width: 0;
  height: 42px;
  box-sizing: border-box;
  border-radius: var(--radius-md);
  padding: 0 14px;
  background: var(--panel);
  border-color: var(--line);
  font-size: 13px;
}
.composer input:focus { outline: none; border-color: var(--teal); box-shadow: var(--ring); }
.composer button { height: 40px; padding: 0 22px; flex: none; }
.stop { background: var(--panel); border-color: var(--line); color: var(--rose); }

@media (max-width: 640px) {
  .composer { padding: 8px; }
  .composer input { height: 40px; }
  .composer button { height: 40px; padding: 0 14px; }
}
</style>

<script setup lang="ts">
/** 店铺卡（round44 票 188 从 `App.vue` 拆出）：这是哪家店、能帮什么。 */
import { computed } from 'vue'

const props = defineProps<{
  label: string
  business: string
  guarantees: string
}>()

const initial = computed(() => props.label.slice(0, 1))
</script>

<template>
  <section class="store-card">
    <span class="avatar">{{ initial }}</span>
    <div class="store-main">
      <div class="store-title">
        <strong>{{ label }}</strong>
        <span class="online">在线</span>
      </div>
      <p>{{ business || '在线客服 · 查订单 / 退换 / 生鲜理赔' }}</p>
    </div>
    <div class="guarantee">
      <strong>本店保障</strong>
      <span>{{ guarantees || '退换、取件与理赔口径以店铺政策为准' }}</span>
    </div>
  </section>
</template>

<style scoped>
.store-card {
  box-sizing: border-box;
  display: flex;
  gap: 13px;
  align-items: center;
  background: var(--panel);
  border: 1px solid var(--line);
  border-radius: var(--radius-panel);
  padding: 13px 20px;
  margin: 12px 0;
}
.avatar {
  width: 38px;
  height: 38px;
  border-radius: 9px;
  background: var(--teal);
  color: #fff;
  display: grid;
  place-items: center;
  font-family: var(--serif);
  font-weight: 600;
  font-size: 17px;
  flex: none;
}
.store-main { min-width: 0; flex: 1; }
.store-title { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.store-title strong { font-size: 15px; letter-spacing: -0.01em; }
.store-main p { margin: 3px 0 0; color: var(--ink-3); font-size: 11px; }
.guarantee { display: grid; gap: 3px; justify-items: end; max-width: 44%; text-align: right; }
.guarantee strong { color: var(--teal); font-size: 11px; }
.guarantee span {
  color: var(--ink-3);
  font-size: 11px;
  line-height: 1.45;
  overflow: hidden;
  text-overflow: ellipsis;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.online {
  color: var(--green);
  background: var(--green-soft);
  border: 1px solid var(--green-line);
  border-radius: var(--radius-full);
  font-size: 10px;
  padding: 1px 7px;
  white-space: nowrap;
}
.online::before {
  content: '';
  display: inline-block;
  width: 5px;
  height: 5px;
  margin-right: 4px;
  border-radius: 50%;
  background: var(--green);
  vertical-align: 1px;
}

@media (max-width: 640px) {
  .store-card { padding: 10px 12px; margin: 12px 0; }
  .guarantee { display: none; }
}
</style>

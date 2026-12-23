<script setup lang="ts">
/** 顶栏（round44 票 188 从 `App.vue` 拆出）：品牌、身份徽标、退出。 */
import { computed } from 'vue'

const props = defineProps<{
  demoMode: boolean
  guestMode: boolean
  hasSession: boolean
  /** 当前登录账号；署名取自令牌，页面上改不了（round44 票 190 补回这一格）。 */
  who: string
  /** 店铺名；买家顶栏先回答「我在哪家店」。 */
  storeLabel: string
  /** 本次订单 + 工单数；移动端抽屉入口用它说明还有多少上下文。 */
  activityCount: number
}>()

const emit = defineEmits<{ signOut: []; openActivity: []; openPassword: [] }>()

const identityLabel = computed(() => {
  if (props.demoMode) return '体验买家'
  if (props.guestMode) return '访客'
  return props.who || '买家'
})
</script>

<template>
  <header class="topbar">
    <a class="brand" href="/" aria-label="返回 Aftercare 入口">
      <span class="logo">AC</span>
      <div>
        <strong>Aftercare</strong>
        <small>买家服务</small>
      </div>
    </a>
    <div class="top-right">
      <span v-if="hasSession" class="who" :title="'当前身份：' + identityLabel">{{ who || '买家' }}</span>
      <span v-if="hasSession" class="identity-chip">{{ identityLabel }}</span>
      <button
        v-if="hasSession"
        class="activity-trigger"
        type="button"
        aria-label="打开订单与进度"
        @click="emit('openActivity')"
      >
        <span>订单与进度</span>
        <em v-if="activityCount">{{ activityCount }}</em>
      </button>
      <button v-if="hasSession" class="link" type="button" @click="emit('openPassword')">修改口令</button>
      <button v-if="hasSession" class="link exit" type="button" @click="emit('signOut')">退出</button>
    </div>
  </header>
</template>

<style scoped>
.topbar {
  position: sticky;
  top: 0;
  z-index: 10;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  height: 56px;
  margin: 0;
  padding: 0 2px;
  background: transparent;
  border-bottom: 1px solid var(--line);
}
.brand { display: flex; align-items: center; gap: 10px; color: inherit; text-decoration: none; }
.logo {
  width: 30px; height: 30px; border-radius: 8px; background: var(--teal); color: #fff;
  display: grid; place-items: center; font-size: 12px; font-weight: 650; letter-spacing: 0.3px;
}
.brand strong { display: block; font-size: 15px; line-height: 1.15; letter-spacing: -0.01em; }
.brand small { color: var(--ink-3); font-size: 11px; }
.top-right { display: flex; align-items: center; gap: 10px; }
.who {
  font-size: 12px; color: var(--ink-3); max-width: 160px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.identity-chip {
  font-size: 11px;
  color: var(--teal-ink);
  background: var(--teal-soft);
  border: 1px solid var(--teal-line);
  border-radius: var(--radius-full);
  padding: 2px 9px;
  white-space: nowrap;
}
.activity-trigger {
  display: none;
  align-items: center;
  gap: 7px;
  min-height: 36px;
  padding: 0 10px;
  color: var(--ink-2);
  background: var(--panel);
  border-color: var(--line);
}
.activity-trigger em {
  min-width: 18px;
  padding: 0 5px;
  border-radius: var(--radius-xs);
  background: var(--teal-soft);
  color: var(--teal-ink);
  font-size: 12px;
  font-style: normal;
  line-height: 18px;
  font-variant-numeric: tabular-nums;
}

@media (max-width: 960px) {
  .activity-trigger { display: inline-flex; }
}

@media (max-width: 640px) {
  .topbar { height: 56px; padding: 0; }
  .brand { gap: 8px; }
  .brand small { display: none; }
  .who { display: none; }
  .identity-chip { display: none; }
  .top-right { gap: 6px; }
  /* 触屏目标 ≥40px（round47 票 196）；桌面密度不变。 */
  .topbar .link {
    display: inline-flex; align-items: center; justify-content: center;
    min-height: 40px; min-width: 44px; padding: 0 10px;
  }
}
</style>

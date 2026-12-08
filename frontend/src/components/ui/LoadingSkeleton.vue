<script setup>
defineProps({
  rows: { type: Number, default: 4 }
})
</script>

<template>
  <div class="ui-skeleton" aria-busy="true" aria-label="加载中">
    <div v-for="index in rows" :key="index" class="ui-skeleton-row">
      <span class="ui-skeleton-block" :style="{ width: `${36 + ((index * 11) % 28)}%` }" />
      <span class="ui-skeleton-block short" />
    </div>
  </div>
</template>

<style scoped>
.ui-skeleton {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-2);
  padding: var(--mp-space-3) 0;
}

.ui-skeleton-row {
  display: flex;
  align-items: center;
  gap: var(--mp-space-4);
  height: var(--mp-table-row-height);
}

.ui-skeleton-block {
  height: 12px;
  border-radius: var(--mp-radius-sm);
  background: linear-gradient(90deg, var(--mp-surface-hover), var(--mp-bg-page), var(--mp-surface-hover));
  background-size: 200% 100%;
  animation: ui-skeleton 1.2s ease-in-out infinite;
}

.ui-skeleton-block.short {
  width: 18%;
  margin-left: auto;
}

@keyframes ui-skeleton {
  0% { background-position: 200% 0; }
  100% { background-position: -200% 0; }
}
</style>

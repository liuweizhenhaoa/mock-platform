<script setup>
defineProps({
  rows: { type: Number, default: 4 }
})
</script>

<template>
  <div class="pt-skeleton ui-skeleton" aria-busy="true" aria-label="加载中">
    <div v-for="index in rows" :key="index" class="pt-skeleton-row">
      <span class="pt-skeleton-block" :style="{ width: `${36 + ((index * 11) % 28)}%` }" />
      <span class="pt-skeleton-block short" />
    </div>
  </div>
</template>

<style scoped>
.ui-skeleton {
  padding: var(--pt-space-3) 0;
}
</style>

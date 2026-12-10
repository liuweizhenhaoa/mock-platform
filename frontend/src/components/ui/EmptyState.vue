<script setup>
import PtIcon from './PtIcon.vue'

defineProps({
  title: { type: String, default: '暂无数据' },
  description: { type: String, default: '' },
  plain: { type: Boolean, default: false },
  icon: { type: String, default: 'inbox' }
})
</script>

<template>
  <div class="pt-empty ui-empty" :class="{ 'is-plain': plain }">
    <span class="pt-empty-icon" aria-hidden="true"><PtIcon :name="icon" :size="18" /></span>
    <div class="pt-empty-title">{{ title }}</div>
    <p v-if="description" class="pt-empty-desc ui-empty-desc">{{ description }}</p>
    <div v-if="$slots.actions" class="pt-empty-actions ui-empty-actions">
      <slot name="actions" />
    </div>
  </div>
</template>

<style scoped>
.ui-empty {
  margin: 0;
}

.ui-empty-desc {
  margin: 0;
}

.ui-empty-actions {
  margin-top: 4px;
}
</style>

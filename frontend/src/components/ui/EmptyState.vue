<script setup>
defineProps({
  title: { type: String, default: '暂无数据' },
  description: { type: String, default: '' },
  plain: { type: Boolean, default: false }
})
</script>

<template>
  <div class="ui-empty" :class="{ 'is-plain': plain }">
    <el-empty :description="title" :image-size="72">
      <p v-if="description" class="ui-empty-desc">{{ description }}</p>
      <div v-if="$slots.actions" class="ui-empty-actions">
        <slot name="actions" />
      </div>
    </el-empty>
  </div>
</template>

<style scoped>
.ui-empty {
  padding: var(--mp-space-5) 0;
  border: 1px dashed var(--mp-border);
  border-radius: var(--mp-radius);
  background: var(--mp-surface);
}

.ui-empty.is-plain {
  border: none;
  background: transparent;
}

.ui-empty-desc {
  margin: 0 0 var(--mp-space-3);
  max-width: 480px;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.ui-empty-actions {
  display: flex;
  justify-content: center;
  gap: var(--mp-space-2);
}
</style>

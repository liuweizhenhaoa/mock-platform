<script setup>
defineProps({
  title: { type: String, default: '加载失败' },
  message: { type: String, default: '' }
})
defineEmits(['retry'])
</script>

<template>
  <div class="ui-error" role="alert">
    <div class="ui-error-mark">!</div>
    <div class="ui-error-body">
      <div class="ui-error-title">{{ title }}</div>
      <p v-if="message" class="ui-error-message">{{ message }}</p>
    </div>
    <el-button type="primary" plain @click="$emit('retry')">重试</el-button>
  </div>
</template>

<style scoped>
.ui-error {
  display: flex;
  align-items: center;
  gap: var(--mp-space-3);
  padding: var(--mp-space-4);
  border: 1px solid var(--mp-border);
  border-left: 3px solid var(--mp-danger);
  border-radius: var(--mp-radius);
  background: var(--mp-danger-soft);
}

.ui-error-mark {
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--mp-font-sm);
  font-weight: 600;
  color: var(--mp-text-inverse);
  background: var(--mp-danger);
}

.ui-error-body {
  flex: 1;
  min-width: 0;
}

.ui-error-title {
  font-size: var(--mp-font-base);
  font-weight: 600;
  color: var(--mp-text);
}

.ui-error-message {
  margin: 2px 0 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
  word-break: break-word;
}
</style>

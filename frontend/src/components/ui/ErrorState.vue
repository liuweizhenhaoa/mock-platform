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
  gap: var(--pt-space-3);
  padding: var(--pt-space-4);
  border: 1px solid var(--pt-line);
  border-left: 3px solid var(--pt-danger);
  border-radius: var(--pt-r-md);
  background: var(--pt-p0-soft);
}

.ui-error-mark {
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: var(--pt-font-sm);
  font-weight: 600;
  color: var(--pt-text-inverse);
  background: var(--pt-danger);
}

.ui-error-body {
  flex: 1;
  min-width: 0;
}

.ui-error-title {
  font-size: var(--pt-font-base);
  font-weight: 600;
  color: var(--pt-text);
}

.ui-error-message {
  margin: 2px 0 0;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
  word-break: break-word;
}
</style>

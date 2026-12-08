<script setup>
defineProps({
  title: { type: String, required: true },
  subtitle: { type: String, default: '' }
})
</script>

<template>
  <header class="ui-page-head">
    <div class="ui-page-head-text">
      <h1 class="ui-page-title">{{ title }}</h1>
      <p v-if="subtitle || $slots.subtitle" class="ui-page-subtitle">
        <slot name="subtitle">{{ subtitle }}</slot>
      </p>
    </div>
    <div v-if="$slots.actions" class="ui-page-actions">
      <slot name="actions" />
    </div>
  </header>
</template>

<style scoped>
.ui-page-head {
  min-height: 56px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-4);
  margin-bottom: var(--mp-space-4);
  flex-wrap: wrap;
}

.ui-page-head-text {
  min-width: 0;
}

.ui-page-title {
  margin: 0;
  font-size: var(--mp-font-lg);
  line-height: var(--mp-line-lg);
  font-weight: 600;
  color: var(--mp-text);
}

.ui-page-subtitle {
  margin: 2px 0 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ui-page-actions {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  flex-wrap: wrap;
  flex: none;
}

@media (max-width: 960px) {
  .ui-page-head {
    align-items: flex-start;
  }
  .ui-page-subtitle {
    white-space: normal;
  }
  .ui-page-actions {
    width: 100%;
  }
}
</style>

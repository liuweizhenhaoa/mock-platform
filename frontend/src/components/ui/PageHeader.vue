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
  min-height: 52px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-4);
  margin-bottom: var(--pt-space-4);
  flex-wrap: wrap;
}

.ui-page-head-text {
  min-width: 0;
}

.ui-page-title {
  margin: 0;
  font-size: 19px;
  line-height: 1.35;
  font-weight: 700;
  letter-spacing: -0.2px;
  color: var(--pt-text);
}

.ui-page-subtitle {
  margin: 3px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: var(--pt-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ui-page-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  flex: none;
}

@media (max-width: 760px) {
  .ui-page-head {
    align-items: flex-start;
  }
  .ui-page-title {
    font-size: 16.5px;
  }
  .ui-page-subtitle {
    white-space: normal;
  }
  .ui-page-actions {
    width: 100%;
  }
}
</style>

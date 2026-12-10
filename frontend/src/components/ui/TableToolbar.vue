<script setup>
defineProps({
  dense: { type: Boolean, default: false }
})
</script>

<template>
  <div class="ui-table-toolbar" :class="{ dense }">
    <div class="ui-table-toolbar-left">
      <slot name="left" />
      <slot name="selection" />
    </div>
    <div v-if="$slots.right" class="ui-table-toolbar-right">
      <slot name="right" />
    </div>
  </div>
</template>

<style scoped>
.ui-table-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  min-height: 48px;
  padding: 0 0 var(--pt-space-2);
  flex-wrap: wrap;
}

.ui-table-toolbar.dense {
  min-height: 40px;
}

.ui-table-toolbar-left,
.ui-table-toolbar-right {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.ui-table-toolbar-left {
  flex: 1;
  min-width: 0;
}
</style>

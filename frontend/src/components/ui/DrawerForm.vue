<script setup>
import { ElMessageBox } from 'element-plus'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  title: { type: String, required: true },
  subtitle: { type: String, default: '' },
  size: { type: String, default: '900px' },
  dirty: { type: Boolean, default: false },
  tabs: { type: Array, default: () => [] },
  activeTab: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'update:activeTab', 'closed'])

function setVisible(value) {
  emit('update:modelValue', value)
  if (!value) emit('closed')
}

async function requestClose() {
  if (!props.dirty) {
    setVisible(false)
    return
  }
  try {
    await ElMessageBox.confirm('当前修改尚未保存，确定关闭吗？', '放弃修改', {
      type: 'warning',
      confirmButtonText: '放弃修改',
      cancelButtonText: '继续编辑'
    })
    setVisible(false)
  } catch (error) {
    // keep editing
  }
}

function handleBeforeClose(done) {
  if (!props.dirty) {
    done()
    return
  }
  ElMessageBox.confirm('当前修改尚未保存，确定关闭吗？', '放弃修改', {
    type: 'warning',
    confirmButtonText: '放弃修改',
    cancelButtonText: '继续编辑'
  }).then(done).catch(() => {})
}

defineExpose({ requestClose })
</script>

<template>
  <el-drawer
    :model-value="modelValue"
    :size="size"
    :with-header="false"
    :before-close="handleBeforeClose"
    class="ui-drawer"
    @update:model-value="setVisible"
  >
    <div class="ui-drawer-inner">
      <header class="ui-drawer-head">
        <div class="ui-drawer-title-block">
          <h3 class="ui-drawer-title">{{ title }}</h3>
          <p v-if="subtitle" class="ui-drawer-subtitle">{{ subtitle }}</p>
        </div>
        <el-button text class="ui-drawer-close" @click="requestClose">关闭</el-button>
      </header>

      <el-tabs
        v-if="tabs.length"
        class="ui-drawer-tabs"
        :model-value="activeTab"
        @update:model-value="(name) => emit('update:activeTab', name)"
      >
        <el-tab-pane
          v-for="tab in tabs"
          :key="tab.name"
          :label="tab.label"
          :name="tab.name"
        />
      </el-tabs>

      <div class="ui-drawer-body">
        <slot />
      </div>

      <footer v-if="$slots.footer" class="ui-drawer-footer el-drawer__footer">
        <slot name="footer" />
      </footer>
    </div>
  </el-drawer>
</template>

<style scoped>
.ui-drawer :deep(.el-drawer__body) {
  height: 100%;
  padding: 0;
  overflow: hidden;
}

.ui-drawer-inner {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--mp-surface);
}

.ui-drawer-head {
  flex: none;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--mp-space-4);
  padding: var(--mp-space-4) var(--mp-space-6);
  border-bottom: 1px solid var(--mp-border-light);
}

.ui-drawer-title-block {
  min-width: 0;
}

.ui-drawer-title {
  margin: 0;
  font-size: var(--mp-font-md);
  line-height: var(--mp-line-md);
  font-weight: 600;
  color: var(--mp-text);
}

.ui-drawer-subtitle {
  margin: 2px 0 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.ui-drawer-close {
  flex: none;
}

.ui-drawer-tabs {
  flex: none;
  padding: 0 var(--mp-space-6);
  border-bottom: 1px solid var(--mp-border-light);
  background: var(--mp-surface);
}

.ui-drawer-tabs :deep(.el-tabs__header) {
  margin: 0;
}

.ui-drawer-tabs :deep(.el-tabs__nav-wrap::after) {
  display: none;
}

.ui-drawer-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: var(--mp-space-5) var(--mp-space-6);
}

.ui-drawer-footer {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--mp-space-2);
  padding: var(--mp-space-3) var(--mp-space-6);
  border-top: 1px solid var(--mp-border-light);
  background: var(--mp-surface);
}
</style>

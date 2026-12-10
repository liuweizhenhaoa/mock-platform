<script setup>
import { ElMessageBox } from '../../element'
import PtIcon from './PtIcon.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  title: { type: String, required: true },
  subtitle: { type: String, default: '' },
  size: { type: String, default: '900px' },
  dirty: { type: Boolean, default: false },
  tabs: { type: Array, default: () => [] },
  activeTab: { type: String, default: '' },
  // Inline renders the same shell in a master-detail right pane. The @media
  // rule in styles.css turns that pane into a side drawer on narrow screens.
  inline: { type: Boolean, default: false }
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
  <div v-if="inline" class="ui-inline-form">
    <div class="ui-drawer-inner">
      <header class="ui-drawer-head">
        <div class="ui-drawer-title-block">
          <slot name="title">
            <h3 class="ui-drawer-title">{{ title }}</h3>
          </slot>
          <p v-if="subtitle || $slots.subtitle" class="ui-drawer-subtitle">
            <slot name="subtitle">{{ subtitle }}</slot>
          </p>
        </div>
        <div class="ui-drawer-head-actions">
          <slot name="actions" />
          <button type="button" class="ui-drawer-close" aria-label="关闭" @click="requestClose">
            <PtIcon name="x" :size="16" />
          </button>
        </div>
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
  </div>

  <el-drawer
    v-else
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
          <slot name="title">
            <h3 class="ui-drawer-title">{{ title }}</h3>
          </slot>
          <p v-if="subtitle || $slots.subtitle" class="ui-drawer-subtitle">
            <slot name="subtitle">{{ subtitle }}</slot>
          </p>
        </div>
        <div class="ui-drawer-head-actions">
          <slot name="actions" />
          <button type="button" class="ui-drawer-close" aria-label="关闭" @click="requestClose">
            <PtIcon name="x" :size="16" />
          </button>
        </div>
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

.ui-inline-form {
  height: 100%;
  min-height: 0;
  overflow: hidden;
}

.ui-inline-form .ui-drawer-inner {
  height: 100%;
}

.ui-drawer-inner {
  height: 100%;
  display: flex;
  flex-direction: column;
  background: var(--pt-panel);
}

.ui-drawer-head {
  flex: none;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-4);
  padding: 18px 22px 15px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.ui-drawer-title-block {
  min-width: 0;
  flex: 1;
}

.ui-drawer-head-actions {
  flex: none;
  display: flex;
  align-items: center;
  gap: 10px;
}

.ui-drawer-title {
  margin: 0;
  font-size: 17px;
  line-height: 24px;
  font-weight: 700;
  letter-spacing: -0.2px;
  color: var(--pt-text);
}

.ui-drawer-subtitle {
  margin: 3px 0 0;
  font-size: 12px;
  line-height: 18px;
  color: var(--pt-muted);
}

.ui-drawer-close {
  flex: none;
  display: grid;
  place-items: center;
  width: 27px;
  height: 27px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 7px;
  background: transparent;
  color: var(--pt-faint);
  cursor: pointer;
}

.ui-drawer-close:hover {
  background: var(--pt-panel-2);
  border-color: var(--pt-line-soft);
  color: var(--pt-text);
}

.ui-drawer-tabs {
  flex: none;
  padding: 0 var(--pt-space-6);
  border-bottom: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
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
  padding: 18px 22px 22px;
}

.ui-drawer-footer {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: var(--pt-space-2);
  padding: 12px 22px;
  border-top: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}
</style>

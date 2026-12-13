<script setup>
import { computed, nextTick, ref } from 'vue'
import PtIcon from './PtIcon.vue'

const props = defineProps({
  modelValue: { type: String, default: '' },
  fallback: { type: String, default: '未命名' },
  placeholder: { type: String, default: '输入名称' },
  maxlength: { type: [Number, String], default: 128 },
  disabled: { type: Boolean, default: false },
  invalid: { type: Boolean, default: false },
  tag: { type: String, default: 'h3' },
  inputWidth: { type: String, default: '440px' }
})

const emit = defineEmits(['update:modelValue', 'change'])

const editing = ref(false)
const draft = ref('')
const inputRef = ref(null)

const text = computed(() => String(props.modelValue || '').trim())
const display = computed(() => text.value || props.fallback)

function start() {
  if (props.disabled) return
  draft.value = text.value
  editing.value = true
  nextTick(() => {
    const input = inputRef.value
    if (!input) return
    input.focus?.()
    input.select?.()
  })
}

function commit() {
  if (!editing.value) return
  editing.value = false
  const value = draft.value.trim()
  if (value === text.value) return
  emit('update:modelValue', value)
  emit('change', value)
}

function cancel() {
  editing.value = false
  draft.value = text.value
}

function onKeydown(event) {
  if (event.key === 'Enter') {
    event.preventDefault()
    commit()
  } else if (event.key === 'Escape') {
    event.preventDefault()
    cancel()
  }
}

defineExpose({ start, focus: start })
</script>

<template>
  <div class="editable-title" :style="{ '--et-input-width': inputWidth }">
    <el-input
      v-if="editing"
      ref="inputRef"
      v-model="draft"
      :maxlength="maxlength"
      :placeholder="placeholder"
      class="editable-title-input"
      @keydown="onKeydown"
      @blur="commit"
    />
    <component :is="tag" v-else class="editable-title-text-wrap">
      <button
        type="button"
        class="editable-title-text"
        :class="{
          'is-placeholder': !text,
          'is-invalid': invalid,
          'is-disabled': disabled
        }"
        :title="disabled ? display : '点击编辑名称'"
        @click="start"
      >
        <span class="editable-title-label">{{ display }}</span>
        <PtIcon v-if="!disabled" name="edit" :size="12" class="editable-title-pen" />
      </button>
    </component>
  </div>
</template>

<style scoped>
.editable-title {
  display: inline-flex;
  align-items: center;
  min-width: 0;
  max-width: 100%;
}

.editable-title-input {
  width: var(--et-input-width);
  max-width: 100%;
}

.editable-title-input :deep(.el-input__wrapper) {
  font-size: var(--pt-font-lg, 18px);
  font-weight: 650;
  letter-spacing: -0.01em;
}

.editable-title-text-wrap {
  margin: 0;
  font-size: inherit;
  font-weight: inherit;
  line-height: inherit;
  min-width: 0;
}

.editable-title-text {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  padding: 1px 4px;
  margin-left: -4px;
  border: 1px solid transparent;
  border-radius: 6px;
  background: transparent;
  color: inherit;
  font: inherit;
  letter-spacing: inherit;
  text-align: left;
  cursor: text;
}

.editable-title-text:hover {
  border-color: var(--pt-line-soft);
  background: var(--pt-panel-2);
}

.editable-title-text:focus-visible {
  border-color: var(--pt-accent);
  background: var(--pt-panel-2);
}

.editable-title-label {
  flex: 0 0 auto;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.editable-title-text.is-placeholder .editable-title-label {
  color: var(--pt-faint);
  font-weight: 500;
}

.editable-title-text.is-invalid {
  border-color: var(--pt-danger);
}

.editable-title-pen {
  flex: none;
  opacity: 0.35;
  transition: opacity var(--pt-dur-fast) var(--pt-ease-out);
}

.editable-title-text:hover .editable-title-pen,
.editable-title-text:focus-visible .editable-title-pen {
  opacity: 0.85;
}

.editable-title-text.is-disabled {
  cursor: default;
}

.editable-title-text.is-disabled:hover {
  border-color: transparent;
  background: transparent;
}
</style>

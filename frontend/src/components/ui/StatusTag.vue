<script setup>
import { computed } from 'vue'

const props = defineProps({
  status: { type: String, default: 'neutral' },
  label: { type: String, default: '' },
  effect: { type: String, default: 'light' }
})

const STATUS_MAP = {
  success: { type: 'success', label: '成功' },
  warning: { type: 'warning', label: '警告' },
  danger: { type: 'danger', label: '异常' },
  error: { type: 'danger', label: '异常' },
  info: { type: 'info', label: '信息' },
  neutral: { type: 'info', label: '-' },
  online: { type: 'success', label: '在线' },
  offline: { type: 'danger', label: '离线' },
  enabled: { type: 'success', label: '启用' },
  disabled: { type: 'info', label: '停用' },
  valid: { type: 'success', label: '有效' },
  revoked: { type: 'danger', label: '已吊销' },
  pending: { type: 'warning', label: '待处理' },
  invalid: { type: 'danger', label: '失败' }
}

const meta = computed(() => STATUS_MAP[props.status] || { type: 'info', label: props.status })
</script>

<template>
  <el-tag :type="meta.type" :effect="effect" size="small" class="ui-status-tag">
    {{ label || meta.label }}
  </el-tag>
</template>

<style scoped>
.ui-status-tag {
  font-weight: 500;
}
</style>

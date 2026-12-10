<script setup>
import { computed } from 'vue'

const props = defineProps({
  environment: { type: Object, default: null }
})

const visible = computed(() => props.environment?.production === true)
const environmentLabel = computed(() =>
  props.environment ? `${props.environment.name}（${props.environment.code}）` : '当前环境'
)
</script>

<template>
  <el-alert
    v-if="visible"
    class="production-lock"
    type="error"
    show-icon
    :closable="false"
    title="生产环境禁止 Mock"
    :description="`${environmentLabel}已标记为生产环境：平台拒绝新建、启用与导入 Mock 规则，探针不会下发也不会应用任何规则，业务请求全部走真实链路。`"
  />
</template>

<style scoped>
.production-lock {
  margin-bottom: var(--pt-space-4);
}
</style>

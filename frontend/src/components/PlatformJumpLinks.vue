<script setup>
import { computed } from 'vue'
import { buildCheckLink, buildRadarLink } from '../utils/deepLink'

const props = defineProps({
  batch: { type: String, default: '' },
  traceId: { type: String, default: '' },
  variant: { type: String, default: 'button' }
})

const visible = computed(() => Boolean(String(props.batch || '').trim() || String(props.traceId || '').trim()))
const params = computed(() => ({ batch: props.batch, traceId: props.traceId }))
const radarUrl = computed(() => buildRadarLink(params.value))
const checkUrl = computed(() => buildCheckLink(params.value))
</script>

<template>
  <span v-if="visible" class="platform-jump-links" :class="`platform-jump-links--${variant}`">
    <template v-if="variant === 'link'">
      <el-link :href="radarUrl" target="_blank" rel="noopener" type="primary">在 Radar 查看</el-link>
      <el-link :href="checkUrl" target="_blank" rel="noopener" type="primary">在对账查看</el-link>
    </template>
    <template v-else>
      <el-button size="small" tag="a" :href="radarUrl" target="_blank" rel="noopener">在 Radar 查看</el-button>
      <el-button size="small" tag="a" :href="checkUrl" target="_blank" rel="noopener">在对账查看</el-button>
    </template>
  </span>
</template>

<style scoped>
.platform-jump-links {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}

.platform-jump-links :deep(.el-button + .el-button) {
  margin-left: 0;
}

.platform-jump-links :deep(.el-link + .el-link) {
  margin-left: 0;
}
</style>

<script setup>
import { useDeepLinkStore } from '../store/deepLink'

defineProps({
  hint: { type: String, default: '' }
})
const emit = defineEmits(['clear'])
const deepLink = useDeepLinkStore()
</script>

<template>
  <div v-if="deepLink.hasContext" class="deep-link-banner" role="status">
    <span class="deep-link-banner-label">跨平台深链上下文</span>
    <span v-if="deepLink.batch" class="deep-link-chip">
      batch <b class="mono">{{ deepLink.batch }}</b>
    </span>
    <span v-if="deepLink.traceId" class="deep-link-chip">
      traceId <b class="mono">{{ deepLink.traceId }}</b>
    </span>
    <span v-if="deepLink.runId" class="deep-link-chip">
      runId <b class="mono">{{ deepLink.runId }}</b>
    </span>
    <span v-if="hint" class="deep-link-banner-hint">{{ hint }}</span>
    <el-button link type="primary" size="small" @click="emit('clear')">清除</el-button>
  </div>
</template>

<style scoped>
.deep-link-banner {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: var(--pt-space-3);
  padding: 8px 12px;
  border: 1px solid var(--pt-accent-border, var(--pt-line-soft));
  border-radius: var(--pt-radius-md, 8px);
  background: var(--pt-accent-soft);
  color: var(--pt-text);
  font-size: var(--pt-font-xs, 12px);
}

.deep-link-banner-label {
  font-weight: 600;
  color: var(--pt-accent-text);
}

.deep-link-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  color: var(--pt-muted);
}

.deep-link-chip b {
  color: var(--pt-text);
  font-weight: 600;
}

.deep-link-banner-hint {
  color: var(--pt-muted);
}
</style>

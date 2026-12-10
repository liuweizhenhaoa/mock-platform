<script setup>
import { computed } from 'vue'

const props = defineProps({
  // Preferred API: accent | ok | warn | danger | info | purple | neutral | p0..p3
  tone: { type: String, default: '' },
  // Element Plus <el-tag type> compatibility: success | warning | danger | info | primary
  type: { type: String, default: 'info' },
  // Kept so callers can migrate from <el-tag effect="plain"> without changing behavior.
  effect: { type: String, default: 'light' }
})

const TYPE_TONES = {
  primary: 'accent',
  success: 'ok',
  warning: 'warn',
  danger: 'danger',
  error: 'danger',
  info: 'neutral'
}

const resolvedTone = computed(() => props.tone || TYPE_TONES[props.type] || 'neutral')
</script>

<template>
  <span class="pt-badge" :class="`pt-badge--${resolvedTone}`"><slot /></span>
</template>

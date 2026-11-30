<script setup lang="ts">
import { computed } from 'vue'
import { Check, CircleAlert, Info, RefreshCw } from '@lucide/vue'

const props = withDefaults(defineProps<{ tone?: 'error' | 'success' | 'info' | 'loading' }>(), { tone: 'info' })
const icon = computed(() => ({ error: CircleAlert, success: Check, info: Info, loading: RefreshCw })[props.tone])
</script>

<template>
  <div class="feedback-message" :data-tone="tone" :role="tone === 'error' ? 'alert' : 'status'">
    <component :is="icon" :size="17" :class="{ spinning: tone === 'loading' }" aria-hidden="true" />
    <div class="feedback-message-content"><slot /></div>
  </div>
</template>

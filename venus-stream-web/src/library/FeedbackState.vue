<script setup lang="ts">
import { computed, type Component } from 'vue'
import { CircleAlert, FolderOpen, RefreshCw } from '@lucide/vue'

const props = defineProps<{
  state: 'loading' | 'empty' | 'error'
  title: string
  description?: string
  icon?: Component
}>()
const glyph = computed(() => props.icon || (props.state === 'error' ? CircleAlert : props.state === 'loading' ? RefreshCw : FolderOpen))
</script>

<template>
  <div class="feedback-state" :data-state="state" :role="state === 'error' ? 'alert' : 'status'">
    <span class="feedback-state-icon" aria-hidden="true">
      <component :is="glyph" :size="23" :stroke-width="1.65" :class="{ spinning: state === 'loading' }" />
    </span>
    <p class="feedback-title">{{ title }}</p>
    <p v-if="description" class="feedback-description">{{ description }}</p>
    <div v-if="$slots.actions" class="button-row"><slot name="actions" /></div>
  </div>
</template>

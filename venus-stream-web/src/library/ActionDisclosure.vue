<script setup lang="ts">
import { onUnmounted, useTemplateRef } from 'vue'

defineProps<{ label?: string }>()
const details = useTemplateRef<HTMLDetailsElement>('details')
const summary = useTemplateRef<HTMLElement>('summary')

function close(returnFocus = false) {
  if (details.value) details.value.open = false
  if (returnFocus) summary.value?.focus({ preventScroll: true })
}

function outside(event: Event) {
  if (!(event.target instanceof Element) || details.value?.contains(event.target)) return
  const transfersFocus = event.type === 'focusin'
    || event.target.closest('a[href], button, input, select, textarea, summary, label, [tabindex], [contenteditable]')
  close(!transfersFocus && Boolean(details.value?.contains(document.activeElement)))
}

function listen(active: boolean) {
  if (active) {
    document.addEventListener('pointerdown', outside)
    document.addEventListener('focusin', outside)
  } else {
    document.removeEventListener('pointerdown', outside)
    document.removeEventListener('focusin', outside)
  }
}

onUnmounted(() => listen(false))
</script>

<template>
  <details ref="details" class="action-disclosure" @toggle="listen(Boolean(details?.open))"
    @keydown.esc.stop.prevent="close(true)">
    <summary ref="summary" :aria-label="label"><slot name="label" /></summary>
    <div class="action-surface"><slot :close="close" /></div>
  </details>
</template>

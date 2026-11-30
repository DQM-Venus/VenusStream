<script setup lang="ts">
import { Pause, Play } from '@lucide/vue'

withDefaults(defineProps<{ playing?: boolean; filled?: boolean; size?: number }>(), { size: 19 })
</script>

<template>
  <component :is="playing ? Pause : Play" :size="size" class="playback-glyph"
    :fill="filled && !playing ? 'currentColor' : 'none'" aria-hidden="true" />
</template>

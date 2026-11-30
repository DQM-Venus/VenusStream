<script setup lang="ts">
import { shallowRef, useTemplateRef, watchEffect } from 'vue'
import { Film, FolderClosed, Music2 } from '@lucide/vue'
import { observeThumbnail } from './thumbnailQueue'

const props = withDefaults(defineProps<{ id: string; folder?: boolean; audio?: boolean; version?: string; enabled?: boolean }>(), {
  enabled: true,
})
const anchor = useTemplateRef<HTMLSpanElement>('anchor')
const image = shallowRef('')
const decoded = shallowRef(false)

watchEffect(onCleanup => {
  const element = anchor.value
  if (!element || props.enabled === false || props.folder || props.audio) return
  const url = '/api/media/' + encodeURIComponent(props.id) + '/thumbnail?v=' + encodeURIComponent(props.version || '')
  const stop = observeThumbnail(element, url, src => { image.value = src })
  onCleanup(() => {
    stop()
    decoded.value = false
    image.value = ''
  })
}, { flush: 'post' })
</script>

<template>
  <span ref="anchor" class="thumbnail-preview" :class="{ 'folder-preview': folder, 'audio-preview': audio }" aria-hidden="true">
    <FolderClosed v-if="folder" :size="26" :stroke-width="1.35" />
    <Music2 v-else-if="audio" :size="26" :stroke-width="1.35" />
    <Film v-else :size="25" :stroke-width="1.35" />
    <img v-if="image" :key="image" :src="image" :class="{ 'thumbnail-decoded': decoded }" alt="" decoding="async"
      @load="decoded = true" @error="image = ''; decoded = false" />
  </span>
</template>

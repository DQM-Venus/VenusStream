<script setup lang="ts">
import { computed, inject } from 'vue'
import { ArrowUpRight, X } from '@lucide/vue'
import PlaybackGlyph from './PlaybackGlyph.vue'
import { audioPlayerKey } from './useAudioPlayer'
import type { CaptionSource } from './captionLibrary'

const props = defineProps<{ source: CaptionSource | null; desktop: boolean }>()
const emit = defineEmits<{ close: []; open: [] }>()
const player = inject(audioPlayerKey)!
const { current, position, duration, playing, loading } = player
const frame = computed(() => props.source?.frame(position.value))
const stateText = computed(() => {
  const source = props.source
  if (!source || source.pending.value) return '正在查找字幕'
  if (!source.tracks.value.length) return '这条音轨没有字幕'
  if (!source.selected.value) return '字幕已关闭'
  if (source.error.value) return '字幕读取失败'
  return '等待下一句'
})
</script>

<template>
  <aside v-if="current" class="caption-window" :class="{ 'caption-window-inline': !desktop }" aria-label="字幕小窗"
    tabindex="-1" @keydown.esc="!desktop && emit('close')">
    <div class="caption-window-head">
      <button class="icon-button" type="button" :aria-label="playing ? '暂停音频' : '继续播放音频'" :disabled="loading"
        @click="player.toggle()">
        <PlaybackGlyph :playing="playing" :size="17" />
      </button>
      <button class="caption-window-title" type="button" :title="current.title" @click="emit('open')">
        <span>{{ current.title }}</span><ArrowUpRight :size="15" aria-hidden="true" />
        <span class="sr-only">返回播放详情</span>
      </button>
      <button class="icon-button" type="button" aria-label="关闭字幕小窗" @click="emit('close')"><X :size="18" aria-hidden="true" /></button>
    </div>
    <div class="caption-window-body">
      <p :key="'current-' + (frame?.current || stateText)" class="caption-window-current"
        :class="{ 'caption-window-idle': !frame?.current }">{{ frame?.current || stateText }}</p>
      <p v-if="frame?.next" :key="'next-' + frame.next" class="caption-window-next">{{ frame.next }}</p>
    </div>
    <progress v-if="duration" :value="Math.min(position, duration)" :max="duration" aria-label="播放位置" />
  </aside>
</template>

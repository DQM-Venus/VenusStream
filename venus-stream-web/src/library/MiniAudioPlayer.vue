<script setup lang="ts">
import { inject } from 'vue'
import { X } from '@lucide/vue'
import CaptionWindowMenu from './CaptionWindowMenu.vue'
import PlaybackGlyph from './PlaybackGlyph.vue'
import { formatDuration } from './format'
import { audioPlayerKey } from './useAudioPlayer'

defineProps<{ href: string }>()
const emit = defineEmits<{ open: [event: MouseEvent] }>()
const player = inject(audioPlayerKey)!
const { current, position, duration, playing, loading, problem } = player
</script>

<template>
  <aside v-if="current" class="mini-audio-player" aria-label="音频正在播放">
    <progress v-if="duration" :value="Math.min(position, duration)" :max="duration" aria-label="播放位置" />
    <div class="mini-audio-content">
      <button class="icon-button mini-audio-toggle" type="button" :disabled="loading" :aria-label="playing ? '暂停音频' : '继续播放音频'"
        @click="player.toggle()">
        <PlaybackGlyph :playing="playing" />
      </button>
      <a class="mini-audio-link" :href="href" @click="emit('open', $event)">
        <strong>{{ current.title }}</strong>
        <span>{{ formatDuration(Math.floor(position)) }} · {{ current.format.toUpperCase() }}</span>
      </a>
      <p v-if="problem" class="sr-only" role="status">{{ problem }}</p>
      <CaptionWindowMenu compact :disabled="!player.context.value?.captions.length" />
      <button class="icon-button" type="button" aria-label="关闭音频播放器" @click="player.clear()"><X :size="20" aria-hidden="true" /></button>
    </div>
  </aside>
</template>

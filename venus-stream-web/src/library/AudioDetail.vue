<script setup lang="ts">
import { computed, inject, nextTick, onBeforeUnmount, onMounted, shallowRef, useTemplateRef } from 'vue'
import { ChevronDown, Download, PictureInPicture2, SkipBack, SkipForward, X } from '@lucide/vue'
import AudioCaptions from './AudioCaptions.vue'
import CaptionWindowMenu from './CaptionWindowMenu.vue'
import PlaybackGlyph from './PlaybackGlyph.vue'
import StatusMessage from './StatusMessage.vue'
import { getAudioContext, messageFrom, type AudioContext, type MediaItem } from './api'
import { captionLibraryKey } from './captionLibrary'
import { codecLabel, formatBytes, formatDuration } from './format'
import { audioPlayerKey } from './useAudioPlayer'
import { captionWindowKey } from './useCaptionWindow'

const props = defineProps<{ item: MediaItem; resumeSeconds: number }>()
const player = inject(audioPlayerKey)!
const captionWindow = inject(captionWindowKey)!
const captions = inject(captionLibraryKey)!.forMedia(props.item.id)
const context = shallowRef<AudioContext | null>(null)
const contextError = shallowRef('')
const scrubbing = shallowRef<number | null>(null)
const expanded = shallowRef(false)
const reader = useTemplateRef<HTMLDialogElement>('reader')
let request: AbortController | undefined
const active = computed(() => player.current.value?.id === props.item.id)
const isPlaying = computed(() => active.value && player.playing.value)
const duration = computed(() => (active.value ? player.duration.value : props.item.metadata?.durationSeconds) || 0)
const position = computed(() => active.value ? player.position.value : props.resumeSeconds)
const shownPosition = computed(() => scrubbing.value ?? position.value)
const jump = computed(() => active.value ? player.seekRevision.value : 0)
const android = /Android/i.test(navigator.userAgent)
const apkAvailable = shallowRef(false)
const needsCompanion = computed(() => android && !captionWindow.videoAvailable.value)
const companion = computed(() => {
  const query = new URLSearchParams({ server: location.origin, id: props.item.id,
    positionMs: String(Math.round(position.value * 1000)), caption: captions.selected.value || '' })
  const fallback = new URL(location.href)
  fallback.hash = 'android-companion'
  return 'intent://play?' + query + '#Intent;scheme=venusstream;package=com.venus.stream.companion;S.browser_fallback_url='
    + encodeURIComponent(fallback.href) + ';end'
})
const details = computed(() => {
  const audio = props.item.metadata?.audio
  return [
    audio?.codec && codecLabel(audio.codec),
    audio?.sampleRate && (audio.sampleRate / 1000).toLocaleString('zh-CN') + ' kHz',
    audio?.bitsPerSample && audio.bitsPerSample + ' 位',
    audio?.channels && (audio.channels === 2 ? '立体声' : audio.channels + ' 声道'),
    formatBytes(props.item.sizeBytes),
  ].filter(Boolean).join(' · ')
})
const rates = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]

async function loadContext() {
  request?.abort()
  const current = new AbortController()
  request = current
  contextError.value = ''
  if (player.current.value?.id === props.item.id && player.context.value) {
    context.value = player.context.value
    captions.setTracks(context.value.captions)
  }
  try {
    const info = await getAudioContext(props.item.id, current.signal)
    if (!current.signal.aborted) {
      context.value = info
      captions.setTracks(info.captions)
      player.updateContext(props.item.id, info)
    }
  } catch (reason) {
    if (!current.signal.aborted) contextError.value = messageFrom(reason, '无法读取音频目录与字幕。')
  }
}

function play() {
  if (active.value) player.toggle()
  else player.start(props.item, context.value, props.resumeSeconds)
}

function seek(seconds: number) {
  scrubbing.value = null
  if (active.value && !player.failed.value) player.seek(seconds)
  else player.start(props.item, context.value, seconds)
}

function step(id: string | null | undefined) {
  if (id) void player.openNeighbor(props.item.id, id)
}

function handoff() {
  if (active.value) player.pause()
}

async function openReader() {
  expanded.value = true
  await nextTick()
  reader.value?.showModal()
}

onMounted(() => {
  void loadContext()
  if (android) void fetch('/assets/app-debug.apk', { method: 'HEAD' }).then(result => {
    apkAvailable.value = result.ok && !result.headers.get('Content-Type')?.includes('text/html')
  }).catch(() => {})
})
onBeforeUnmount(() => request?.abort())
</script>

<template>
  <section class="audio-detail" aria-label="音频播放器">
    <div class="audio-deck">
      <div class="audio-heading">
        <span class="audio-format">{{ item.format.toUpperCase() }}</span>
        <h1 id="detail-title" tabindex="-1">{{ item.title }}</h1>
      </div>
      <div class="audio-controls">
        <div class="audio-control-content">
          <div class="audio-transport">
            <button class="icon-button" type="button" aria-label="上一首" :disabled="!context?.previousId"
              @click="step(context?.previousId)"><SkipBack :size="19" aria-hidden="true" /></button>
            <button class="button button-primary audio-play" type="button" :disabled="active && player.loading.value" @click="play">
              <PlaybackGlyph :playing="isPlaying" filled />
              {{ active && player.failed.value ? '重试播放' : isPlaying ? '暂停' : position ? '继续播放' : '播放' }}
            </button>
            <button class="icon-button" type="button" aria-label="下一首" :disabled="!context?.nextId"
              @click="step(context?.nextId)"><SkipForward :size="19" aria-hidden="true" /></button>
            <label class="audio-speed">
              <span class="sr-only">播放倍速</span>
              <select :value="player.rate.value" @change="player.setRate(Number(($event.target as HTMLSelectElement).value))">
                <option v-for="rate in rates" :key="rate" :value="rate">{{ rate }}×</option>
              </select>
            </label>
          </div>
          <div class="audio-timeline">
            <div class="audio-times"><span>{{ formatDuration(Math.floor(shownPosition)) }}</span><span>{{ formatDuration(duration || null) }}</span></div>
            <input class="audio-seek" type="range" min="0" :max="Math.max(duration, 0.1)" step="0.1"
              :value="Math.min(shownPosition, duration)" :disabled="!duration" aria-label="音频播放进度"
              :aria-valuetext="formatDuration(shownPosition) + ' / ' + formatDuration(duration || null)"
              :style="{ '--played': (duration ? Math.min(100, shownPosition / duration * 100) : 0) + '%' }"
              @input="scrubbing = Number(($event.target as HTMLInputElement).value)"
              @change="seek(Number(($event.target as HTMLInputElement).value))" @pointercancel="scrubbing = null" />
          </div>
          <StatusMessage v-if="active && player.problem.value" class="audio-error" tone="error">
            <p>{{ player.problem.value }}</p>
            <a v-if="player.failed.value" class="action-item" :href="'/api/media/' + encodeURIComponent(item.id) + '/download'" download>
              <Download :size="17" aria-hidden="true" /> 下载原文件
            </a>
          </StatusMessage>
        </div>
      </div>
      <div class="audio-actions">
        <CaptionWindowMenu :disabled="!active || !context?.captions.length" />
        <a v-if="needsCompanion && context?.captions.length" class="button button-soft" :href="companion" @click="handoff">
          <PictureInPicture2 :size="17" aria-hidden="true" /> 在安卓字幕小窗播放
        </a>
        <slot name="actions" />
        <a v-if="needsCompanion && apkAvailable" id="android-companion" class="back-link" href="/assets/app-debug.apk" download="VenusStream-字幕伴侣.apk">下载安卓字幕伴侣</a>
      </div>
      <details class="audio-info">
        <summary>音频信息 <ChevronDown :size="15" aria-hidden="true" /></summary>
        <p>{{ details }}</p>
      </details>
    </div>
    <div class="audio-lyrics">
      <AudioCaptions v-if="context" :source="captions" :time="position" :jump="jump" @seek="seek" @expand="openReader" />
      <div v-else class="caption-state" :role="contextError ? 'alert' : 'status'">
        <p>{{ contextError || '正在查找字幕' }}</p>
        <button v-if="contextError" class="button button-soft" type="button" @click="loadContext">重试</button>
      </div>
    </div>
    <dialog v-if="expanded" ref="reader" class="caption-reader" aria-label="字幕阅读模式" @close="expanded = false">
      <div class="caption-reader-bar">
        <button class="icon-button" type="button" :aria-label="isPlaying ? '暂停音频' : '继续播放音频'" @click="play">
          <PlaybackGlyph :playing="isPlaying" />
        </button>
        <strong>{{ item.title }}</strong>
        <button class="icon-button" type="button" aria-label="退出字幕阅读模式" @click="reader?.close()">
          <X :size="20" aria-hidden="true" />
        </button>
      </div>
      <AudioCaptions expanded :source="captions" :time="position" :jump="jump" @seek="seek" />
    </dialog>
  </section>
</template>

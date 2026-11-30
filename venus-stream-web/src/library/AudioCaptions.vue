<script setup lang="ts">
import { computed, nextTick, shallowRef, useId, useTemplateRef, watch } from 'vue'
import { Maximize2, RotateCcw } from '@lucide/vue'
import type { CaptionTrack } from './api'
import { formatDuration } from './format'
import type { CaptionSource } from './captionLibrary'

const props = defineProps<{ source: CaptionSource; time: number; jump: number; expanded?: boolean }>()
const emit = defineEmits<{ seek: [seconds: number]; expand: [] }>()
const { tracks, selected, cues, pending, error } = props.source
const title = useId()
const follow = shallowRef(true)
const padding = shallowRef(0)
const pane = useTemplateRef<HTMLElement>('caption-pane')
const lines = useTemplateRef<HTMLOListElement>('caption-lines')
const frame = computed(() => props.source.frame(props.time))
const active = computed(() => new Set(frame.value.active))
const languages = typeof Intl.DisplayNames === 'function' ? new Intl.DisplayNames('zh-CN', { type: 'language' }) : null
let alignment = 0

async function center(smooth: boolean) {
  const ticket = ++alignment
  await nextTick()
  if (!follow.value || ticket !== alignment) return
  const area = pane.value
  const row = lines.value?.children.item(frame.value.anchor)
  if (!area || !row) return
  const box = area.getBoundingClientRect()
  const line = row.getBoundingClientRect()
  const top = area.scrollTop + line.top - box.top + (line.height - area.clientHeight) / 2
  const canAnimate = smooth && !matchMedia('(prefers-reduced-motion: reduce)').matches
  area.scrollTo({ top: Math.max(0, top), behavior: canAnimate ? 'smooth' : 'instant' })
}

watch(pane, (area, _before, cleanup) => {
  if (!area) return
  const resize = new ResizeObserver(() => {
    if (!area.clientHeight) return
    padding.value = Math.max(0, Math.floor(area.clientHeight / 2) - 22)
    void center(false)
  })
  resize.observe(area)
  cleanup(() => resize.disconnect())
})

watch([() => frame.value.anchor, cues, () => props.jump, follow], ([anchor, rows, jump, enabled], before) => {
  if (!enabled) return
  const smooth = before[3] && rows === before[1] && jump === before[2] && Math.abs(anchor - before[0]) === 1
  void center(smooth)
}, { flush: 'post' })

function suspend() {
  if (!follow.value) return
  follow.value = false
  const area = pane.value
  if (area) area.scrollTo({ top: area.scrollTop, behavior: 'instant' })
}

function resume() {
  follow.value = true
  pane.value?.focus({ preventScroll: true })
  void center(false)
}

function seek(seconds: number) {
  follow.value = true
  emit('seek', seconds)
  void center(false)
}

function scrollKeys(event: KeyboardEvent) {
  if (['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End'].includes(event.key)) suspend()
}

function trackLabel(track: CaptionTrack) {
  const type = track.format.toUpperCase()
  if (!track.language) return type + (track.format === 'lrc' ? ' 歌词' : ' 字幕')
  let language = track.language
  try { language = languages?.of(language) || language } catch { /* 保留无法转换的语言标签。 */ }
  return language + ' · ' + type
}
</script>

<template>
  <section class="audio-captions" :class="{ 'expanded-captions': expanded }" :aria-labelledby="title">
    <header class="caption-heading">
      <h2 :id="title">字幕与歌词</h2>
      <div class="caption-options">
        <select v-if="tracks.length" :value="selected" aria-label="字幕轨道"
          @change="source.choose(($event.target as HTMLSelectElement).value)">
          <option value="">关闭字幕</option>
          <option v-for="track in tracks" :key="track.id" :value="track.id" :title="track.name">{{ trackLabel(track) }}</option>
        </select>
        <button v-if="!expanded && tracks.length" class="icon-button" type="button" title="展开字幕"
          aria-label="展开字幕" @click="emit('expand')"><Maximize2 :size="18" aria-hidden="true" /></button>
      </div>
    </header>
    <div v-if="!tracks.length || !selected || pending || error" class="caption-state" :role="error ? 'alert' : 'status'">
      <p>{{ !tracks.length ? '未找到这条音轨的字幕。' : !selected ? '字幕已关闭。' : error || '正在读取字幕' }}</p>
      <button v-if="error" class="button button-soft" type="button" @click="source.load()">重试字幕</button>
    </div>
    <template v-else>
      <div ref="caption-pane" class="caption-scroll" tabindex="0" aria-label="滚动字幕"
        @wheel.passive="suspend" @touchmove.passive="suspend" @pointerdown.self="suspend" @keydown="scrollKeys">
        <ol ref="caption-lines" class="caption-lines" aria-label="字幕时间轴" :style="{ '--caption-padding': padding + 'px' }">
          <li v-for="(cue, index) in cues" :key="index">
            <button class="caption-line" type="button" :aria-current="active.has(index) ? 'true' : undefined"
              @click="seek(cue.startMs / 1000)">
              <span class="caption-time">{{ formatDuration(Math.floor(cue.startMs / 1000)) }}</span>
              <span class="caption-text">{{ cue.text }}</span>
            </button>
          </li>
        </ol>
      </div>
      <button v-if="!follow" class="button button-soft caption-return" type="button" @click="resume">
        <RotateCcw :size="16" aria-hidden="true" /> 回到当前句
      </button>
    </template>
  </section>
</template>

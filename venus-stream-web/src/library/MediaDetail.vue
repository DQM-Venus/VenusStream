<script setup lang="ts">
import { computed, inject, nextTick, onMounted, onUnmounted, shallowRef, useTemplateRef, watch } from 'vue'
import { ArrowLeft, ChevronDown, TriangleAlert } from '@lucide/vue'
import AudioDetail from './AudioDetail.vue'
import FeedbackState from './FeedbackState.vue'
import MediaFileActions from './MediaFileActions.vue'
import PlaybackActions from './PlaybackActions.vue'
import PlaybackGlyph from './PlaybackGlyph.vue'
import StatusMessage from './StatusMessage.vue'
import ThumbnailPreview from './ThumbnailPreview.vue'
import VideoPlayer from './VideoPlayer.vue'
import { getMedia, getMediaState, getVideoNeighbors, messageFrom, setFavorite, setProgress,
  type MediaItem, type MediaState, type VideoNeighbors } from './api'
import { codecLabel, formatBytes, formatDuration, formatFps } from './format'
import { audioPlayerKey } from './useAudioPlayer'
import { autoNextVideo, type VideoTrackPreferences } from './videoPreferences'

const props = defineProps<{ id: string; returnUrl: string; returnLabel: string; handoff?: VideoTrackPreferences }>()
const emit = defineEmits<{ back: [event: MouseEvent]; ready: []; folder: [id: string];
  neighbor: [id: string, preferences: VideoTrackPreferences]; consumed: [] }>()
const item = shallowRef<MediaItem | null>(null)
const saved = shallowRef<MediaState | null>(null)
const error = shallowRef('')
const actionError = shallowRef('')
const message = shallowRef('')
const busy = shallowRef(false)
const position = shallowRef('')
const mode = shallowRef<'preview' | 'browser' | 'failed'>('preview')
const playbackError = shallowRef('')
const failedAt = shallowRef(0)
const neighbors = shallowRef<VideoNeighbors | null>(null)
const countdown = shallowRef<number | null>(null)
let nextTimer: number | undefined
const player = useTemplateRef<InstanceType<typeof VideoPlayer>>('player')
const fallback = useTemplateRef<HTMLElement>('fallback')
const controller = new AbortController()
const audio = inject(audioPlayerKey)!
const isAudio = computed(() => item.value?.kind === 'audio')
const metadata = computed(() => item.value?.metadata)
const resumeSeconds = computed(() => saved.value?.watched ? 0 : (saved.value?.positionMs || 0) / 1000)
const playbackStatus = computed(() => {
  if (isAudio.value && audio.current.value?.id === props.id) {
    if (audio.finished.value) return '已听完'
    if (audio.playing.value) return '正在收听'
    return audio.position.value ? '已听到 ' + formatDuration(audio.position.value) : '未开始'
  }
  if (saved.value?.watched) return isAudio.value ? '已听完' : '已看'
  if (resumeSeconds.value) return (isAudio.value ? '已听到 ' : '已看到 ') + formatDuration(resumeSeconds.value)
  return '未开始'
})
const summary = computed(() => {
  if (!item.value) return ''
  const media = metadata.value
  return [
    item.value.format.toUpperCase(),
    media?.width && media.height ? media.width + ' × ' + media.height : null,
    media?.durationSeconds ? formatDuration(media.durationSeconds) : null,
    formatBytes(item.value.sizeBytes),
  ].filter(Boolean).join(' · ')
})
const facts = computed(() => {
  const m = metadata.value
  return [
    { label: '分辨率', value: m?.width && m.height ? m.width + ' × ' + m.height : '—' },
    { label: '帧率', value: formatFps(m?.frameRate) },
    { label: '视频编码', value: [codecLabel(m?.videoCodec), m?.profile].filter(Boolean).join(' · ') },
    { label: '像素格式', value: m?.pixelFormat || '—' },
    { label: '时长', value: formatDuration(m?.durationSeconds) },
    { label: '平均总码率', value: m?.bitrate ? (m.bitrate / 1000000).toFixed(2) + ' Mb/s' : '—' },
  ]
})
const tracks = computed(() => [
  { label: '音轨', items: metadata.value?.audioTracks || [] },
  { label: '字幕', items: metadata.value?.subtitleTracks || [] },
])

async function load() {
  error.value = ''
  try {
    const [info, state] = await Promise.all([getMedia(props.id, controller.signal), getMediaState(props.id, controller.signal)])
    item.value = info
    saved.value = state
    position.value = state.positionMs ? formatDuration(state.positionMs / 1000) : ''
    if (info.kind === 'video') {
      void getVideoNeighbors(props.id, controller.signal).then(result => { neighbors.value = result }).catch(() => {})
      if (props.handoff) {
        const preferences = props.handoff
        emit('consumed')
        await nextTick()
        if (!controller.signal.aborted) play(resumeSeconds.value, preferences)
      }
    }
  } catch (reason) {
    if (!controller.signal.aborted) error.value = messageFrom(reason, '无法读取媒体详情。')
  }
}

async function action(task: () => Promise<void>, success?: string) {
  busy.value = true
  message.value = ''
  actionError.value = ''
  try {
    await task()
    saved.value = await getMediaState(props.id, controller.signal)
    position.value = saved.value.positionMs ? formatDuration(saved.value.positionMs / 1000) : ''
    message.value = success || ''
  } catch (reason) {
    if (!controller.signal.aborted) actionError.value = messageFrom(reason, '操作未完成。')
  } finally {
    busy.value = false
  }
}

function manual() {
  const text = position.value.trim()
  if (!/^\d{1,6}(?::[0-5]\d){0,2}$/.test(text)) {
    actionError.value = '请输入秒数，或使用 分:秒、时:分:秒。'
    return
  }
  const seconds = text.split(':').map(Number).reduce((total, part) => total * 60 + part, 0)
  void action(() => setProgress(props.id, seconds * 1000, false), '播放位置已保存。')
}

function markWatched() {
  void action(() => setProgress(props.id, 0, !saved.value?.watched), '播放状态已更新。')
}

onMounted(load)
onUnmounted(() => { cancelNext(); controller.abort() })
watch([item, error], () => {
  if (item.value || error.value) emit('ready')
}, { flush: 'post' })
watch(audio.playing, playing => { if (playing) player.value?.pause() })

function play(seconds: number, preferences?: VideoTrackPreferences) {
  cancelNext()
  if (audio.playing.value || audio.loading.value) audio.pause()
  playbackError.value = ''
  mode.value = 'browser'
  void player.value?.playFrom(seconds, preferences)
}

function failed(reason: string, at: number) {
  cancelNext()
  playbackError.value = reason
  failedAt.value = at
  mode.value = 'failed'
  void nextTick(() => fallback.value?.focus({ preventScroll: true }))
}

function cancelNext() {
  window.clearInterval(nextTimer)
  countdown.value = null
}

function openNeighbor(id: string) {
  cancelNext()
  emit('neighbor', id, player.value?.trackPreferences() ?? {})
}

function completed() {
  const next = neighbors.value?.next
  cancelNext()
  if (!next || !autoNextVideo.value) return
  const until = Date.now() + 8000
  countdown.value = 8
  nextTimer = window.setInterval(() => {
    const remaining = Math.ceil((until - Date.now()) / 1000)
    if (remaining <= 0) openNeighbor(next.id)
    else countdown.value = remaining
  }, 250)
}

watch(autoNextVideo, value => { if (!value) cancelNext() })
</script>

<template>
  <article class="detail-view" :class="{ 'audio-detail-view': isAudio }" data-route-active
    :data-route-ready="item || error ? '' : undefined" aria-labelledby="detail-title">
    <a class="back-link" :href="returnUrl" @click="emit('back', $event)">
      <ArrowLeft :size="17" aria-hidden="true" /> 返回{{ returnLabel }}
    </a>

    <h1 v-if="!item" id="detail-title" class="sr-only" tabindex="-1">媒体详情</h1>
    <FeedbackState v-if="error" state="error" :title="error">
      <template #actions><button class="button button-soft" type="button" @click="load">重试</button></template>
    </FeedbackState>
    <FeedbackState v-else-if="!item" state="loading" title="正在读取媒体详情" />
    <template v-else>
      <AudioDetail v-if="isAudio" :item="item" :resume-seconds="resumeSeconds">
        <template #actions>
          <MediaFileActions :id="id" :favorite="Boolean(saved?.favorite)" :busy="busy" audio
            @favorite="action(() => setFavorite(id, !saved?.favorite))" />
        </template>
      </AudioDetail>
      <template v-else>
      <div class="detail-heading detail-toolbar">
        <div>
          <h1 id="detail-title" tabindex="-1">{{ item.title }}</h1>
          <p>{{ summary }}</p>
        </div>
        <MediaFileActions :id="id" :favorite="Boolean(saved?.favorite)" :busy="busy"
          @favorite="action(() => setFavorite(id, !saved?.favorite))" />
      </div>
      <section class="playback-area" aria-label="影片播放">
        <VideoPlayer ref="player" :item="item" @failed="failed" @playing="audio.pause(); cancelNext()" @completed="completed">
          <ThumbnailPreview :id="id" :version="String(item.modifiedAt)" />
          <template v-if="neighbors?.previous || neighbors?.next" #queue>
            <div class="playback-controls">
              <button v-if="neighbors.previous" class="button button-soft" type="button"
                :title="neighbors.previous.title" @click="openNeighbor(neighbors.previous.id)">上一个视频</button>
              <button v-if="neighbors.next" class="button button-soft" type="button"
                :title="neighbors.next.title" @click="openNeighbor(neighbors.next.id)">下一个视频</button>
              <button v-if="neighbors.folder" class="button button-soft" type="button"
                @click="emit('folder', neighbors.folder.id)">所在目录</button>
              <label v-if="neighbors.next" class="helper"><input v-model="autoNextVideo" type="checkbox" /> 自动续播</label>
            </div>
            <div v-if="countdown != null && neighbors.next" class="playback-controls" data-countdown>
              <p role="status">{{ countdown }} 秒后播放 {{ neighbors.next.title }}</p>
              <button class="button button-primary" type="button" @click="openNeighbor(neighbors.next.id)">立即播放</button>
              <button class="button button-soft" type="button" @click="cancelNext">取消续播</button>
            </div>
          </template>
        </VideoPlayer>
        <p v-if="mode === 'failed'" ref="fallback" class="feedback-message" data-tone="error" tabindex="-1" role="status">
          <TriangleAlert :size="17" aria-hidden="true" />
          <span class="feedback-message-content">{{ playbackError }}</span>
        </p>
        <div class="playback-controls">
          <template v-if="mode !== 'browser'">
            <button class="button button-primary" type="button" @click="play(mode === 'failed' ? failedAt : resumeSeconds)">
              <PlaybackGlyph :size="17" filled />
              {{ mode === 'failed' ? '重试网页播放' : resumeSeconds ? '继续播放 · ' + formatDuration(resumeSeconds) : '播放' }}
            </button>
            <button v-if="resumeSeconds" class="button button-soft" type="button" @click="play(0)">从头播放</button>
          </template>
          <PlaybackActions :media-id="id" :prominent="mode === 'failed'" @external-play="() => { audio.pause(); player?.pause() }" />
        </div>
      </section>
      </template>
      <StatusMessage v-if="actionError" tone="error">{{ actionError }}</StatusMessage>
      <StatusMessage v-if="message" tone="success">{{ message }}</StatusMessage>
      <div class="detail-sections">
          <details class="detail-section">
            <summary><span>{{ isAudio ? '收听状态' : '观看状态' }} <small>{{ playbackStatus }}</small></span><ChevronDown :size="16" aria-hidden="true" /></summary>
            <div>
            <form class="manual-form" @submit.prevent="manual">
              <label>{{ isAudio ? '记录收听位置' : '记录观看位置' }} <input v-model="position" placeholder="如 12:35" maxlength="12" /></label>
              <button class="button button-soft" :disabled="busy" type="submit">保存</button>
            </form>
            <button class="button button-soft" :disabled="busy" type="button" @click="markWatched">
              {{ isAudio ? (saved?.watched ? '标记未听' : '标记已听完') : (saved?.watched ? '标记未看' : '标记已看') }}
            </button>
            </div>
          </details>
        <details v-if="!isAudio" class="detail-section">
          <summary>视频参数 <ChevronDown :size="16" aria-hidden="true" /></summary>
          <div>
          <p v-if="item.probeStatus === 'failed'" class="helper">参数读取失败。可在影片库重新扫描。</p>
          <dl class="fact-grid">
            <div v-for="fact in facts" :key="fact.label">
              <dt>{{ fact.label }}</dt><dd>{{ fact.value }}</dd>
            </div>
          </dl>
          </div>
        </details>
        <details v-if="!isAudio" class="detail-section">
          <summary>音轨和字幕 <ChevronDown :size="16" aria-hidden="true" /></summary>
          <div>
          <div v-for="group in tracks" :key="group.label" class="track-group">
            <h3>{{ group.label }}</h3>
            <ul v-if="group.items.length">
              <li v-for="(track, index) in group.items" :key="index">
                {{ [track.title, codecLabel(track.codec), track.language, track.channels && track.channels + ' 声道'].filter(Boolean).join(' · ') }}
              </li>
            </ul>
            <p v-else class="helper">{{ metadata ? '无' : '—' }}</p>
          </div>
          </div>
        </details>
      </div>
    </template>
  </article>
</template>

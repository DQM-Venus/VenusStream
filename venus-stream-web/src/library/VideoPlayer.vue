<script setup lang="ts">
import { computed, nextTick, shallowRef, useTemplateRef } from 'vue'
import { Maximize, Minimize, RotateCcw, RotateCw, Volume2, VolumeX } from '@lucide/vue'
import type { MediaItem } from './api'
import { codecLabel, formatDuration } from './format'
import PlaybackGlyph from './PlaybackGlyph.vue'
import StatusMessage from './StatusMessage.vue'
import { useVideoFullscreen } from './useVideoFullscreen'
import { useVideoGestures, videoSpeeds } from './useVideoGestures'
import { useVideoPlayback } from './useVideoPlayback'
import { useVideoSubtitles } from './useVideoSubtitles'
import { startQuality, type VideoTrackPreferences } from './videoPreferences'

const props = defineProps<{ item: MediaItem }>()
const emit = defineEmits<{ failed: [reason: string, position: number]; playing: []; completed: [] }>()
const video = useTemplateRef<HTMLVideoElement>('video')
const shell = useTemplateRef<HTMLElement>('shell')
const {
  phase, quality, started, label, note, time, offset, duration, tracks, trackIndex, canConvertAudio, muted, playFrom,
  playing, waiting, metadata, error, tick, pause, stop, record, ended, toggle,
  seek, seekRelative, selectQuality, selectTrack, toggleMute, volumeChanged,
  dimensions, sessionInfo, changes, resolution, measuredFps, startedInMs, bufferCount,
} = useVideoPlayback(props.item, video, () => emit('playing'), (reason, at) => emit('failed', reason, at), () => emit('completed'))
const {
  options: subtitleOptions, selected: subtitle, hasSupported: hasWebSubtitles, error: subtitleError,
  loading: loadingSubtitles, select: selectSubtitle, retry: retrySubtitles, sync: syncSubtitles,
  applyPreference, preference: subtitlePreference,
} = useVideoSubtitles(props.item, video, { time, offset, duration, started })
const { mode: fullscreenMode, immersive, direction, controlsVisible, revealControls, toggleFullscreen, rotate } =
  useVideoFullscreen(shell, video, computed(() => phase.value === 'playing'))
const fullscreenLabel = computed(() => fullscreenMode.value === 'inline' ? '全屏'
  : fullscreenMode.value === 'page' ? '退出网页放大' : '退出全屏')
const playerControls = computed(() => started.value && fullscreenMode.value !== 'video')
const gestures = useVideoGestures(video, playerControls, { seekRelative, toggle, toggleMute, toggleFullscreen })
const { rate, notice } = gestures
const scrubbing = shallowRef<number | null>(null)
const qualityNames = {
  original: '原画', audio: '原画 · 兼容音轨', compatible: '兼容', economy: '流畅',
}
const streamMethod = computed(() => quality.value === 'original' ? '原文件直出'
  : quality.value === 'audio' ? '原视频流 + AAC 双声道'
    : sessionInfo.value?.encoder === 'nvenc' ? 'NVIDIA 视频转码' : '软件视频转码')
const outputFps = computed(() => {
  const sourceRate = props.item.metadata?.frameRate
  if ((quality.value === 'original' || quality.value === 'audio') && sourceRate) return sourceRate + ' FPS'
  return measuredFps.value ? '实测约 ' + measuredFps.value + ' FPS' : '等待测量'
})

function changeTime(event: Event) {
  scrubbing.value = null
  seek(Number((event.target as HTMLInputElement).value))
}

function loadMetadata() {
  metadata()
  gestures.syncRate()
  syncSubtitles()
}

function startPlayback(seconds: number, preferences?: VideoTrackPreferences) {
  if (preferences?.subtitle) applyPreference(preferences.subtitle)
  playFrom(seconds, preferences?.audio)
  void nextTick(() => video.value?.focus({ preventScroll: true }))
}

function trackPreferences(): VideoTrackPreferences {
  const audio = tracks.find(track => track.streamIndex === trackIndex.value)
  return { audio, subtitle: subtitlePreference() }
}

defineExpose({ playFrom: startPlayback, pause: stop, trackPreferences })
</script>

<template>
  <div ref="shell" class="video-shell"
    :class="{ 'video-immersive': immersive, 'video-page-fullscreen': fullscreenMode === 'page',
      'video-controls-hidden': immersive && !controlsVisible }"
    :data-direction="direction" :data-fullscreen="fullscreenMode"
    @pointermove="revealControls" @pointerdown="revealControls" @keydown="revealControls(); gestures.keydown($event)">
    <div class="video-shell-inner">
      <div class="player-panel">
        <slot v-if="!started" />
        <video v-show="started" ref="video" class="video-element" :class="{ 'video-gestures-enabled': playerControls }"
          :controls="fullscreenMode === 'video'" tabindex="0"
          @pointerdown="gestures.pointerDown" @pointermove="gestures.pointerMove" @pointerup="gestures.pointerUp"
          @pointercancel="gestures.cancel" @lostpointercapture="gestures.lostCapture" @contextmenu="gestures.contextMenu"
          playsinline preload="metadata" aria-label="网页播放器" @loadedmetadata="loadMetadata" @playing="playing"
          @waiting="waiting" @pause="pause" @seeked="record" @ended="ended" @timeupdate="tick"
          @volumechange="volumeChanged" @resize="dimensions" @error="error" />
        <p v-if="notice && playerControls" class="video-gesture-feedback" role="status">{{ notice }}</p>
        <p v-if="phase === 'encoding' || phase === 'loading' || phase === 'waiting'" class="video-status" role="status">
          {{ phase === 'encoding' ? (sessionInfo?.phase === 'queued' ? '播放请求排队中'
            : quality === 'audio' ? '正在转换音轨' : '正在准备兼容版')
            : phase === 'waiting' ? '正在缓冲' : '正在加载视频' }}
        </p>
        <p v-if="phase === 'offline'" class="video-status" role="status">网络已断开，连接恢复后继续。</p>
        <button v-if="phase === 'gesture'" class="button button-primary video-status" type="button" @click="toggle">
          <PlaybackGlyph :size="17" /> 开始播放
        </button>
      </div>
      <div v-if="started || phase === 'failed' || $slots.queue" class="video-settings">
        <div v-if="playerControls" class="video-timeline">
          <button class="icon-button" type="button" aria-keyshortcuts="Space K"
            :aria-label="phase === 'playing' ? '暂停' : '播放'" @click="toggle">
            <PlaybackGlyph :playing="phase === 'playing'" />
          </button>
          <button class="icon-button video-jump" type="button" aria-label="后退 15 秒" title="后退 15 秒"
            aria-keyshortcuts="ArrowLeft J" @click="gestures.jump(-1)">
            <RotateCcw :size="17" aria-hidden="true" /><span aria-hidden="true">15</span>
          </button>
          <button class="icon-button video-jump" type="button" aria-label="快进 15 秒" title="快进 15 秒"
            aria-keyshortcuts="ArrowRight L" @click="gestures.jump(1)">
            <RotateCw :size="17" aria-hidden="true" /><span aria-hidden="true">15</span>
          </button>
          <label class="video-position">
            <span class="sr-only">视频播放进度</span>
            <input type="range" min="0" :max="duration" step="0.1" :disabled="!duration"
              :value="Math.min(scrubbing ?? time, duration)" :aria-valuetext="formatDuration(scrubbing ?? time)"
              @input="scrubbing = Number(($event.target as HTMLInputElement).value)" @change="changeTime"
              @pointercancel="scrubbing = null" />
          </label>
          <span class="video-time">{{ formatDuration(scrubbing ?? time) }} / {{ formatDuration(duration || null) }}</span>
          <button class="icon-button" type="button" aria-keyshortcuts="M" :aria-label="muted ? '取消静音' : '静音'" @click="toggleMute">
            <component :is="muted ? VolumeX : Volume2" :size="18" aria-hidden="true" />
          </button>
        </div>
        <div v-if="started" class="video-options">
          <span class="video-quality">{{ label }}</span>
          <span v-if="item.metadata && !tracks.length" class="helper">原片为无声视频</span>
          <label v-if="tracks.some(track => track.streamIndex != null)" class="select-field">
            <span>音轨</span>
            <select aria-label="音轨" :value="trackIndex" @change="selectTrack">
              <option v-for="(track, index) in tracks.filter(track => track.streamIndex != null)" :key="track.streamIndex ?? index"
                :value="track.streamIndex">
                {{ track.title || track.language || ('音轨 ' + (index + 1)) }} · {{ codecLabel(track.codec) }}
              </option>
            </select>
          </label>
          <label v-if="playerControls" class="select-field">
            <select aria-label="播放倍速" :value="rate" @change="gestures.selectRate">
              <option v-for="speed in videoSpeeds" :key="speed" :value="speed">{{ speed }}×</option>
            </select>
          </label>
          <label class="select-field">
            <select aria-label="视频画质" :value="quality"
              @change="selectQuality(($event.target as HTMLSelectElement).value as typeof quality)">
              <option value="original">原画</option>
              <option v-if="canConvertAudio" value="audio">原画 · 兼容音轨</option>
              <option value="compatible">兼容</option>
              <option value="economy">流畅</option>
            </select>
          </label>
          <label v-if="subtitleOptions.length" class="select-field">
            <span>字幕</span>
            <select aria-label="字幕" :value="subtitle ?? ''" @change="selectSubtitle">
              <option value="">关闭</option>
              <option v-for="option in subtitleOptions" :key="option.id" :value="option.id" :disabled="!option.supported">
                {{ option.label }}
              </option>
            </select>
          </label>
          <div class="video-orientation">
            <button class="icon-button" type="button" aria-label="切换横竖屏" title="切换横竖屏" @click="rotate">
              <RotateCw :size="18" aria-hidden="true" />
            </button>
            <button class="icon-button" type="button" aria-keyshortcuts="F" :aria-label="fullscreenLabel" :title="fullscreenLabel"
              @click="toggleFullscreen">
              <component :is="fullscreenMode === 'inline' ? Maximize : Minimize" :size="18" aria-hidden="true" />
            </button>
          </div>
        </div>
        <p v-if="loadingSubtitles" class="helper" role="status">正在读取内嵌字幕</p>
        <p v-else-if="subtitleOptions.length && !hasWebSubtitles" class="helper">此影片的字幕可用外部播放器查看。</p>
        <StatusMessage v-else-if="subtitleError" tone="error">
          {{ subtitleError }} <button type="button" class="button button-soft" @click="retrySubtitles">重试字幕</button>
        </StatusMessage>
        <StatusMessage v-if="note" tone="error">{{ note }}</StatusMessage>
        <p v-if="fullscreenMode === 'page'" class="helper" role="status">浏览器未允许系统全屏，当前为网页内放大。</p>
        <details v-if="started || phase === 'failed'" class="playback-info">
          <summary>播放信息</summary>
          <dl>
            <div><dt>当前档位</dt><dd>{{ label }}</dd></div>
            <div><dt>处理方式</dt><dd>{{ streamMethod }}</dd></div>
            <div><dt>实际画面</dt><dd>{{ resolution || '等待首帧' }} · {{ outputFps }}</dd></div>
            <div v-if="sessionInfo?.phase === 'queued'"><dt>服务端排队</dt><dd>{{ sessionInfo.ahead ?? '—' }} 个任务在前</dd></div>
            <div v-if="sessionInfo?.queueWaitMs != null"><dt>排队耗时</dt><dd>{{ (sessionInfo.queueWaitMs / 1000).toFixed(1) }} 秒</dd></div>
            <div><dt>首帧与缓冲</dt><dd>{{ startedInMs == null ? '等待首帧' : (startedInMs / 1000).toFixed(1) + ' 秒' }} · 缓冲 {{ bufferCount }} 次</dd></div>
          </dl>
          <ul v-if="changes.length" class="playback-changes">
            <li v-for="(change, index) in changes" :key="index">
              {{ change.reason }} {{ change.target ? '切换到「' + qualityNames[change.target] + '」。' : '播放已停止。' }}
            </li>
          </ul>
          <label class="select-field playback-start">
            <span>此浏览器起播档位</span>
            <select v-model="startQuality" aria-label="此浏览器起播档位">
              <option value="audio">原画 · 兼容音轨</option>
              <option value="compatible">兼容</option>
              <option value="economy">流畅</option>
            </select>
          </label>
        </details>
        <slot name="queue" />
      </div>
    </div>
  </div>
</template>

<style scoped>
.video-shell { background: var(--ground); min-width: 0; }
.video-shell-inner { width: 100%; min-width: 0; }
.player-panel { overflow: hidden; }
.video-gestures-enabled { touch-action: manipulation; -webkit-touch-callout: none; user-select: none; }
.video-gesture-feedback {
  position: absolute;
  z-index: 2;
  top: 12px;
  justify-self: center;
  margin: 0;
  padding: 5px 12px;
  border-radius: 999px;
  background: #0a0c09eb;
  color: #fff;
  pointer-events: none;
  font-variant-numeric: tabular-nums;
}
.video-status {
  position: absolute;
  z-index: 1;
  align-self: center;
  padding: 8px 12px;
  border-radius: 8px;
  background: var(--raised);
  color: var(--text);
  font-size: .9rem;
}
button.video-status { background: var(--signal); color: var(--ink); }
.video-settings { padding-top: 5px; }
.video-options, .video-timeline { display: flex; flex-wrap: wrap; align-items: center; gap: 4px 10px; }
.video-timeline { flex-wrap: nowrap; }
.video-jump { gap: 2px; font-size: .75rem; font-variant-numeric: tabular-nums; }
@media (max-width: 420px) {
  .video-timeline { gap: 4px; }
}
.video-position { flex: 1; min-width: 36px; }
.video-position input { width: 100%; min-height: 44px; margin: 0; display: block; }
.video-options label { min-width: 0; }
.video-options select { max-width: min(34vw, 220px); text-overflow: ellipsis; }
.video-time, .video-quality { color: var(--muted); font-size: .86rem; font-variant-numeric: tabular-nums; }
.video-settings > .helper { margin: 4px 0; }
.playback-info { padding-top: 8px; color: var(--muted); font-size: .9rem; }
.playback-info summary { width: fit-content; cursor: pointer; }
.playback-info dl { display: flex; flex-wrap: wrap; gap: 8px 18px; margin: 10px 0; }
.playback-info dd { color: var(--text); margin: 2px 0 0; }
.playback-changes { padding-inline-start: 20px; color: var(--text); }
.playback-start { width: fit-content; margin-block: 8px; }
.video-orientation { display: flex; margin-inline-start: auto; }
.video-immersive { position: relative; overflow: hidden; background: #0a0c09; color: var(--text); overscroll-behavior: contain; }
.video-page-fullscreen { position: fixed; inset: 0; z-index: 20; }
.video-immersive .video-shell-inner { position: relative; width: 100%; height: 100%; }
.video-immersive .player-panel { position: absolute; inset: 0; min-height: 0; max-height: none; aspect-ratio: auto; border: 0; border-radius: 0; }
.video-immersive .video-element { position: absolute; inset: 0; }
.video-immersive .video-settings {
  position: absolute;
  inset: auto 0 0;
  padding: 10px max(12px, env(safe-area-inset-right)) max(8px, env(safe-area-inset-bottom)) max(12px, env(safe-area-inset-left));
  background: linear-gradient(transparent, #0a0c09f2 52%);
  transition: opacity var(--motion-feedback), transform var(--motion-feedback);
}
.video-controls-hidden .video-settings:not(:has(:focus-visible, details[open], [data-countdown])) {
  opacity: 0; pointer-events: none; transform: translateY(6px);
}
@media (orientation: portrait) {
  .video-immersive[data-direction="landscape"] .video-shell-inner {
    position: absolute; top: 50%; left: 50%; width: 100dvh; height: 100dvw;
    transform: translate(-50%, -50%) rotate(90deg);
  }
}
@media (orientation: landscape) {
  .video-immersive[data-direction="portrait"] .video-shell-inner {
    position: absolute; top: 50%; left: 50%; width: 100dvh; height: 100dvw;
    transform: translate(-50%, -50%) rotate(-90deg);
  }
}
</style>

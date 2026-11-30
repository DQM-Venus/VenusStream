import { computed, onBeforeUnmount, onMounted, shallowRef, type Ref } from 'vue'
import type Hls from 'hls.js'
import {
  ApiError, cancelCompatibleStream, compatibleStreamStatus, createCompatibleStream, messageFrom,
  type CompatibleStream, type MediaItem,
} from './api'
import { createPlaybackRecord } from './playbackRecord'
import { matchVideoTrack, startQuality, type TrackChoice } from './videoPreferences'

type Quality = 'original' | CompatibleStream['quality']
type Phase = 'idle' | 'loading' | 'encoding' | 'playing' | 'paused' | 'waiting' | 'offline' | 'gesture' | 'failed'
const directlyPlayableAudio = new Set(['aac', 'mp3', 'opus', 'vorbis', 'flac'])
const copyableVideo = new Set(['h264', 'hevc', 'av1'])
const directMime: Record<string, string> = {
  mp4: 'video/mp4', m4v: 'video/mp4', mov: 'video/quicktime', webm: 'video/webm', mkv: 'video/x-matroska',
}

export function useVideoPlayback(item: MediaItem, video: Readonly<Ref<HTMLVideoElement | null>>,
  onPlaying: () => void, onFailure: (reason: string, position: number) => void, onCompleted: () => void) {
  const phase = shallowRef<Phase>('idle')
  const quality = shallowRef<Quality>('original')
  const output = shallowRef<CompatibleStream['quality'] | null>(null)
  const tracks = item.metadata?.audioTracks ?? []
  const defaultTrack = tracks.find(track => track.defaultTrack) ?? tracks[0]
  const trackIndex = shallowRef(defaultTrack?.streamIndex ?? null)
  const canConvertAudio = tracks.length > 0 && copyableVideo.has(item.metadata?.videoCodec ?? '')
  const time = shallowRef(0)
  const offset = shallowRef(0)
  const duration = shallowRef(item.metadata?.durationSeconds ?? 0)
  const note = shallowRef('')
  const muted = shallowRef(false)
  const sessionInfo = shallowRef<CompatibleStream | null>(null)
  const changes = shallowRef<{ reason: string; target: Quality | null }[]>([])
  const resolution = shallowRef('')
  const measuredFps = shallowRef<number | null>(null)
  const startedInMs = shallowRef<number | null>(null)
  const bufferCount = shallowRef(0)
  let requestedAt = 0
  let fpsSample: { frames: number; media: number } | undefined
  let reconnect: { quality: Quality; position: number; play: boolean } | undefined
  const started = computed(() => phase.value !== 'idle' && phase.value !== 'failed')
  const label = computed(() => quality.value === 'original' ? '原画'
    : quality.value === 'audio' || output.value === 'audio' ? '原画 · 兼容音轨'
      : output.value === 'economy' || quality.value === 'economy' ? '流畅 · 最高 720p / 30 帧' : '兼容 · 最高 1080p / 60 帧')
  const position = () => (video.value?.currentTime ?? 0) + offset.value
  const playback = createPlaybackRecord(item.id, error => { note.value = error }, () => ({
    offset: offset.value, duration: duration.value || null, ready: sourceReady,
  }))
  let generation = 0
  let abort: AbortController | undefined
  let hls: Hls | undefined
  let session: string | undefined
  let sourceReady = false
  let hasPlayed = false
  let armed = false
  let intendsPlayback = false
  let forcedOriginal = false
  let waitingTimer: number | undefined
  let heartbeat: number | undefined
  let pendingSeek: number | undefined
  let hasNextWindow = false
  let stalls: number[] = []
  let slowFragments = 0
  let sample = { at: 0, frames: 0, dropped: 0 }

  function discardStream() {
    abort?.abort()
    hls?.destroy()
    hls = undefined
    window.clearInterval(heartbeat)
    if (session) void cancelCompatibleStream(item.id, session).catch(() => {})
    session = undefined
  }

  function incompatibleAudio(player: HTMLVideoElement) {
    const mime = directMime[item.format]
    const audioCodec = defaultTrack?.codec?.toLowerCase()
    const directType = audioCodec && mime && (/^(mp4|m4v)$/.test(item.format) || item.format === 'webm')
      ? mime.replace('video/', 'audio/') + '; codecs="' + (audioCodec === 'aac' ? 'mp4a.40.2' : audioCodec) + '"' : null
    return audioCodec && (!directlyPlayableAudio.has(audioCodec)
      || (directType && !player.canPlayType(directType)))
  }

  function preferredQuality(player: HTMLVideoElement): Quality {
    if (startQuality.value !== 'audio') return startQuality.value
    if (canConvertAudio) return 'audio'
    const m = item.metadata
    const mime = directMime[item.format]
    const mobile = matchMedia('(pointer: coarse)').matches || /Android|iPhone|iPad/i.test(navigator.userAgent)
    const heavy = m && ((Math.max(m.width || 0, m.height || 0) >= 3800 && (m.frameRate ?? 0) > 60)
      || (m.bitrate ?? 0) > 35_000_000)
    if (mobile && heavy) return 'compatible'
    if (!mime || !player.canPlayType(mime) || incompatibleAudio(player)) {
      return 'compatible'
    }
    return 'original'
  }

  function capped(seconds: number) {
    return Math.max(0, duration.value ? Math.min(seconds, Math.max(0, duration.value - .2)) : seconds)
  }

  function playFrom(seconds: number, preference?: TrackChoice) {
    const player = video.value
    if (!player) return
    forcedOriginal = false
    trackIndex.value = (preference ? matchVideoTrack(tracks, preference) : null)?.streamIndex ?? defaultTrack?.streamIndex ?? null
    const preferred = preferredQuality(player)
    changes.value = []
    bufferCount.value = 0
    void switchTo(preferred === 'original' && trackIndex.value !== (defaultTrack?.streamIndex ?? null) ? 'compatible' : preferred, seconds)
  }

  async function requestPlay(token = generation) {
    const player = video.value
    if (!player) return
    intendsPlayback = true
    try {
      await player.play()
    } catch (error) {
      if (token !== generation) return
      if (error instanceof DOMException && error.name === 'NotAllowedError') {
        intendsPlayback = false
        phase.value = 'gesture'
        window.clearTimeout(waitingTimer)
      } else if (error instanceof DOMException && error.name === 'NotSupportedError') {
        recover('浏览器无法解码当前的音视频。')
      }
    }
  }

  function startWatchdog(token: number, milliseconds: number) {
    window.clearTimeout(waitingTimer)
    waitingTimer = window.setTimeout(() => {
      if (generation === token && intendsPlayback && ['waiting', 'loading'].includes(phase.value)) {
        recover('视频流加载超时，请检查网络后重试。', false)
      }
    }, milliseconds)
  }

  async function switchTo(target: Quality, seconds: number, play = true) {
    const player = video.value
    if (!player) return
    const token = ++generation
    reconnect = undefined
    if (sourceReady) void playback.record(player)
    sourceReady = false
    hasPlayed = false
    armed = false
    intendsPlayback = play
    window.clearTimeout(waitingTimer)
    discardStream()
    player.pause()
    player.removeAttribute('src')
    player.load()
    seconds = capped(seconds)
    time.value = seconds
    offset.value = 0
    quality.value = target
    output.value = null
    sessionInfo.value = null
    resolution.value = ''
    measuredFps.value = null
    startedInMs.value = null
    requestedAt = performance.now()
    fpsSample = undefined
    note.value = ''
    sample = { at: 0, frames: 0, dropped: 0 }
    stalls = []
    slowFragments = 0
    pendingSeek = undefined
    hasNextWindow = false
    phase.value = target === 'original' ? 'loading' : 'encoding'
    if (target === 'original') {
      pendingSeek = seconds
      player.src = item.streamUrl
      armed = true
      if (play) {
        startWatchdog(token, 14000)
        void requestPlay(token)
      }
      return
    }
    const controller = new AbortController()
    abort = controller
    try {
      let state = await createCompatibleStream(item.id, target, Math.round(seconds * 1000), trackIndex.value)
      if (token !== generation) {
        void cancelCompatibleStream(item.id, state.id).catch(() => {})
        return
      }
      session = state.id
      sessionInfo.value = state
      while (state.phase === 'queued' || state.phase === 'encoding') {
        await waitForStatus(controller.signal)
        state = await compatibleStreamStatus(item.id, state.id, controller.signal)
        if (token === generation) sessionInfo.value = state
      }
      if (controller.signal.aborted) return
      if (state.phase === 'failed' || !state.playlistUrl) throw new Error(state.reason || state.error || '兼容视频生成失败。')
      const playlist = state.playlistUrl
      output.value = state.quality
      if (state.quality !== target && state.reason) rememberChange(state.reason, state.quality)
      if (state.quality === 'economy') quality.value = 'economy'
      offset.value = state.startMs / 1000
      hasNextWindow = state.continues
      const startPosition = Math.max(0, seconds - offset.value)
      if (startPosition > .001) pendingSeek = startPosition
      phase.value = 'loading'
      heartbeat = window.setInterval(() => {
        void compatibleStreamStatus(item.id, state.id, controller.signal).then(updated => {
          if (token === generation && updated.phase === 'failed') recover(updated.reason || updated.error || '兼容编码已中断。')
        }).catch(error => {
          if (token === generation) recover(messageFrom(error, '兼容视频连接已中断。'))
        })
      }, 20000)
      if (play) startWatchdog(token, 30000)
      const native = player.canPlayType('application/vnd.apple.mpegurl')
      if (native && /Apple/.test(navigator.vendor)) {
        armed = true
        player.src = playlist
        if (play) void requestPlay(token)
        return
      }
      const { default: Player } = await import('hls.js/light')
      if (token !== generation) return
      if (!Player.isSupported()) {
        if (!native) throw new Error('此浏览器无法播放兼容流。')
        armed = true
        player.src = playlist
        if (play) void requestPlay(token)
        return
      }
      hls = new Player({ startPosition, maxBufferLength: 24, backBufferLength: 120, liveSyncDurationCount: 3 })
      hls.on(Player.Events.MEDIA_ATTACHED, () => hls?.loadSource(playlist))
      hls.on(Player.Events.MANIFEST_PARSED, () => {
        if (token === generation && intendsPlayback) void requestPlay(token)
      })
      hls.on(Player.Events.ERROR, (_type, event) => {
        if (token === generation && event.fatal) {
          recover(event.type === Player.ErrorTypes.NETWORK_ERROR ? '兼容视频加载失败。' : '兼容视频解码失败。')
        }
      })
      hls.on(Player.Events.FRAG_LOADED, (_type, { frag }) => {
        if (token !== generation || quality.value !== 'compatible' || output.value !== 'compatible'
          || document.hidden || frag.stats.aborted) return
        const seconds = (frag.stats.loading.end - frag.stats.loading.first) / 1000
        if (seconds < .4 || frag.stats.loaded < 128000) return
        slowFragments = frag.stats.loaded * 8 / seconds < 5_500_000 ? slowFragments + 1 : 0
        if (slowFragments >= 2 && intendsPlayback) recover('网络带宽不足，准备流畅档。')
      })
      armed = true
      hls.attachMedia(player)
    } catch (error) {
      if (token === generation && !controller.signal.aborted) {
        const reason = error instanceof ApiError && error.status >= 500
          ? messageFrom(error, '服务端资源不足或无法生成兼容视频。')
          : error instanceof TypeError ? '网络连接中断。' : messageFrom(error, '无法准备兼容视频。')
        recover(reason)
      }
    }
  }

  function recover(reason: string, tryAudio = true) {
    if (phase.value === 'idle' || phase.value === 'failed' || phase.value === 'offline') return
    const at = sourceReady ? position() : time.value
    if (!navigator.onLine) {
      reconnect = { quality: quality.value, position: at, play: intendsPlayback }
      rememberChange('网络已断开，连接恢复后将从原位置重试。', quality.value)
      ++generation
      sourceReady = false
      armed = false
      time.value = at
      window.clearTimeout(waitingTimer)
      discardStream()
      video.value?.pause()
      phase.value = 'offline'
      return
    }
    const target = !forcedOriginal && quality.value === 'original' ? (tryAudio && canConvertAudio ? 'audio' : 'compatible')
      : quality.value === 'audio' ? 'compatible' : quality.value === 'compatible' ? 'economy' : null
    rememberChange(reason, target)
    if (target) void switchTo(target, at, intendsPlayback)
    else {
      ++generation
      if (sourceReady) void playback.record(video.value)
      sourceReady = false
      armed = false
      intendsPlayback = false
      window.clearTimeout(waitingTimer)
      discardStream()
      video.value?.pause()
      phase.value = 'failed'
      onFailure(reason, at)
    }
  }

  function online() {
    if (reconnect && phase.value === 'offline') {
      const pending = reconnect
      void switchTo(pending.quality, pending.position, pending.play)
    }
  }

  function rememberChange(reason: string, target: Quality | null) {
    changes.value = [...changes.value.slice(-3), { reason, target }]
  }

  function dimensions() {
    const player = video.value
    if (player?.videoWidth && player.videoHeight) resolution.value = player.videoWidth + ' × ' + player.videoHeight
  }

  function error() {
    if (!armed || !video.value?.error || video.value.error.code === 1) return
    recover(video.value.error.code === 2 ? '视频流连接失败。'
      : video.value.error.code === 3 ? '浏览器解码视频失败。' : '浏览器无法打开这一视频格式。', video.value.error.code !== 2)
  }

  function metadata() {
    const player = video.value
    if (!armed || !player) return
    dimensions()
    if (quality.value === 'original' && Number.isFinite(player.duration)) duration.value = player.duration
    if (pendingSeek !== undefined && pendingSeek > 0) {
      player.currentTime = quality.value === 'original' ? capped(pendingSeek) : pendingSeek
    }
    pendingSeek = undefined
    sourceReady = true
    if (!intendsPlayback && phase.value === 'loading') phase.value = 'paused'
  }

  function playing() {
    const player = video.value
    if (!armed || !player) return
    sourceReady = true
    hasPlayed = true
    if (startedInMs.value == null) startedInMs.value = Math.round(performance.now() - requestedAt)
    intendsPlayback = true
    phase.value = 'playing'
    window.clearTimeout(waitingTimer)
    onPlaying()
    playback.start(player)
  }

  function waiting() {
    if (!armed || !hasPlayed || !intendsPlayback || video.value?.seeking || document.hidden
      || phase.value === 'waiting') return
    phase.value = 'waiting'
    bufferCount.value++
    fpsSample = undefined
    const token = generation
    window.clearTimeout(waitingTimer)
    waitingTimer = window.setTimeout(() => {
      if (token !== generation || phase.value !== 'waiting' || document.hidden) return
      const now = Date.now()
      stalls = stalls.filter(when => when >= now - 30000)
      stalls.push(now)
      if (stalls.length >= 2 && quality.value !== 'economy') recover('视频多次缓冲。', false)
      else startWatchdog(token, quality.value === 'economy' ? 24000 : 10000)
    }, 1900)
  }

  function tick() {
    const player = video.value
    if (!sourceReady || !player) return
    time.value = position()
    playback.tick(player)
    if (phase.value === 'playing' && !player.seeking && player.getVideoPlaybackQuality) {
      const frames = player.getVideoPlaybackQuality().totalVideoFrames
      const media = player.currentTime
      if (!fpsSample || media < fpsSample.media) fpsSample = { frames, media }
      else if (media - fpsSample.media >= 2) {
        const fps = (frames - fpsSample.frames) / (media - fpsSample.media)
        if (fps > 1 && fps <= 300) measuredFps.value = Math.round(fps)
        fpsSample = { frames, media }
      }
    }
    if (quality.value !== 'economy' && phase.value === 'playing' && !document.hidden && player.getVideoPlaybackQuality) {
      const now = performance.now()
      const statistics = player.getVideoPlaybackQuality()
      if (sample.at === 0 || now - sample.at > 10000) {
        const frames = statistics.totalVideoFrames - sample.frames
        const dropped = statistics.droppedVideoFrames - sample.dropped
        const shouldSwitch = sample.at > 0 && frames > 100 && dropped / frames > .10
        sample = { at: now, frames: statistics.totalVideoFrames, dropped: statistics.droppedVideoFrames }
        if (shouldSwitch && !forcedOriginal) recover('当前画质持续掉帧。', false)
      }
    } else {
      sample.at = 0
    }
  }

  function record() {
    void playback.record(video.value)
  }

  async function ended() {
    if (!sourceReady) return
    if (hasNextWindow) {
      void switchTo('audio', position())
      return
    }
    const token = generation
    await playback.record(video.value)
    if (token === generation && (!duration.value || position() >= duration.value - 2)) onCompleted()
  }

  function pause() {
    const player = video.value
    if (!armed || !player || !player.paused || !sourceReady) return
    intendsPlayback = false
    if (phase.value !== 'gesture') phase.value = 'paused'
    window.clearTimeout(waitingTimer)
    record()
  }

  function stop() {
    if (reconnect) reconnect.play = false
    intendsPlayback = false
    const player = video.value
    player?.pause()
    if (!sourceReady && started.value) {
      ++generation
      armed = false
      window.clearTimeout(waitingTimer)
      discardStream()
      if (player) {
        player.removeAttribute('src')
        player.load()
      }
      phase.value = 'paused'
    }
  }

  function toggle() {
    if (phase.value === 'offline' && !navigator.onLine) return
    if (phase.value === 'playing' || phase.value === 'waiting') stop()
    else if (video.value?.ended) void switchTo(quality.value, 0)
    else if (!armed) void switchTo(quality.value, time.value)
    else void requestPlay()
  }

  function selectQuality(target: Quality) {
    const player = video.value
    if (!player) return
    if (target === 'original' && (incompatibleAudio(player) || trackIndex.value !== (defaultTrack?.streamIndex ?? null))) {
      target = canConvertAudio ? 'audio' : 'compatible'
    }
    forcedOriginal = target === 'original'
    void switchTo(target, time.value, !player.paused || !sourceReady)
  }

  function selectTrack(event: Event) {
    const value = Number((event.target as HTMLSelectElement).value)
    trackIndex.value = value
    forcedOriginal = false
    const target = quality.value === 'original' ? (canConvertAudio ? 'audio' : 'compatible') : quality.value
    void switchTo(target, time.value,
      !video.value?.paused || !sourceReady)
  }

  function seek(seconds: number) {
    const player = video.value
    if (!player) return
    const target = capped(seconds)
    fpsSample = undefined
    if (!armed || !sourceReady) {
      void switchTo(quality.value, target, intendsPlayback)
      return
    }
    const relative = target - offset.value
    if (quality.value === 'original' || Array.from({ length: player.buffered.length }, (_value, index) => index)
      .some(index => relative >= player.buffered.start(index) && relative <= player.buffered.end(index))) {
      player.currentTime = Math.max(0, relative)
      time.value = target
    } else {
      void switchTo(quality.value, target, !player.paused)
    }
  }

  function seekRelative(seconds: number) {
    seek((sourceReady ? position() : time.value) + seconds)
  }

  function toggleMute() {
    if (video.value) video.value.muted = !video.value.muted
  }

  function volumeChanged() {
    muted.value = video.value?.muted ?? false
  }

  function leave(event: PageTransitionEvent) {
    record()
    if (!event.persisted) discardStream()
  }

  onMounted(() => {
    window.addEventListener('pagehide', leave)
    window.addEventListener('online', online)
  })
  onBeforeUnmount(() => {
    void playback.close(video.value)
    ++generation
    window.clearTimeout(waitingTimer)
    discardStream()
    window.removeEventListener('pagehide', leave)
    window.removeEventListener('online', online)
  })

  return {
    phase, quality, started, label, note, time, offset, duration, tracks, trackIndex, canConvertAudio, muted, playFrom,
    playing, waiting, metadata, error, tick, pause, stop, record, ended, toggle, seek, seekRelative, selectQuality, selectTrack,
    toggleMute, volumeChanged, dimensions, sessionInfo, changes, resolution, measuredFps, startedInMs, bufferCount,
  }
}

function waitForStatus(signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    const cancel = () => {
      window.clearTimeout(timer)
      reject(signal.reason)
    }
    const timer = window.setTimeout(() => {
      signal.removeEventListener('abort', cancel)
      resolve()
    }, 550)
    if (signal.aborted) cancel()
    else signal.addEventListener('abort', cancel, { once: true })
  })
}

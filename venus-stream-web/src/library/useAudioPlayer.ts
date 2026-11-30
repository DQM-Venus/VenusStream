import { onBeforeUnmount, onMounted, shallowRef, type InjectionKey, type Ref } from 'vue'
import { getAudioContext, getMedia, messageFrom, type AudioContext, type MediaItem } from './api'
import { createPlaybackRecord } from './playbackRecord'

export const audioPlayerKey: InjectionKey<ReturnType<typeof useAudioPlayer>> = Symbol('音频播放器')

export function useAudioPlayer(element: Readonly<Ref<HTMLAudioElement | null>>, switched: (from: string, to: string) => void) {
  const current = shallowRef<MediaItem | null>(null)
  const context = shallowRef<AudioContext | null>(null)
  const position = shallowRef(0)
  const seekRevision = shallowRef(0)
  const duration = shallowRef(0)
  const playing = shallowRef(false)
  const loading = shallowRef(false)
  const failed = shallowRef(false)
  const finished = shallowRef(false)
  const problem = shallowRef('')
  const storedRate = Number(localStorage.getItem('venus-audio-rate'))
  const rate = shallowRef(storedRate >= 0.5 && storedRate <= 2 ? storedRate : 1)
  let recorder: ReturnType<typeof createPlaybackRecord> | undefined
  let nextRequest: AbortController | undefined
  let desired: number | null = null
  let generation = 0

  function updateContext(id: string, info: AudioContext) {
    if (current.value?.id === id) context.value = info
  }

  function setRate(value: number) {
    rate.value = value
    localStorage.setItem('venus-audio-rate', String(value))
    if (element.value) element.value.playbackRate = value
  }

  function time() {
    const player = element.value
    if (!player || desired !== null) return
    position.value = player.currentTime
    recorder?.tick(player)
  }

  function seek(seconds: number) {
    const player = element.value
    if (!player || !current.value || !Number.isFinite(seconds)) return
    const target = Math.max(0, duration.value > 0 ? Math.min(seconds, duration.value) : seconds)
    position.value = target
    seekRevision.value++
    if (target < duration.value) finished.value = false
    if (player.readyState === 0) desired = target
    else player.currentTime = target
  }

  function metadata() {
    const player = element.value
    if (!player) return
    if (Number.isFinite(player.duration)) duration.value = player.duration
    if (desired !== null) {
      const target = desired
      desired = null
      seek(target < duration.value || !duration.value ? target : 0)
    }
  }

  async function playElement() {
    const player = element.value
    if (!player) return
    const token = generation
    loading.value = true
    problem.value = ''
    try {
      await player.play()
    } catch (reason) {
      if (token !== generation || (reason instanceof DOMException && reason.name === 'AbortError')) return
      if (player.error || (reason instanceof DOMException && reason.name === 'NotSupportedError')) fail()
      else problem.value = '请再次点击播放。'
    } finally {
      if (token === generation) loading.value = false
    }
  }

  function start(item: MediaItem, info: AudioContext | null, startAt: number) {
    const player = element.value
    if (!player) return
    nextRequest?.abort()
    if (current.value?.id === item.id && !failed.value && !player.ended) {
      if (info) context.value = info
      seek(startAt)
      void playElement()
      return
    }
    generation++
    void recorder?.close(player, !failed.value || player.readyState > 0)
    player.pause()
    playing.value = false
    current.value = item
    context.value = info
    position.value = startAt
    duration.value = item.metadata?.durationSeconds || 0
    failed.value = false
    finished.value = false
    desired = startAt
    const token = generation
    recorder = createPlaybackRecord(item.id, message => {
      if (token === generation && !failed.value) problem.value = message
    })
    player.src = item.streamUrl
    player.load()
    player.playbackRate = rate.value
    void playElement()
  }

  function onPlaying() {
    const player = element.value
    if (!player || player.paused || !current.value) return
    loading.value = false
    playing.value = true
    recorder?.start(player)
  }

  function onPause() {
    if (!element.value?.paused) return
    playing.value = false
    void recorder?.record(element.value).then(saved => {
      if (saved) window.dispatchEvent(new Event('venus-progress-saved'))
    })
  }

  function onSeek() {
    seekRevision.value++
    time()
    void recorder?.record(element.value)
  }

  function fail() {
    if (!current.value || failed.value) return
    failed.value = true
    loading.value = false
    playing.value = false
    problem.value = current.value.metadata?.audio?.codec === 'alac' && element.value?.error?.code === 4
      ? '此浏览器无法解码这条 ALAC 音频。可以下载原文件后用本地播放器打开。'
      : '网页无法播放这段音频。可以重试或下载原文件。'
  }

  async function openNeighbor(from: string, id: string) {
    nextRequest?.abort()
    const request = new AbortController()
    nextRequest = request
    try {
      const [item, info] = await Promise.all([getMedia(id, request.signal), getAudioContext(id, request.signal)])
      if (request.signal.aborted) return
      start(item, info, 0)
      switched(from, id)
    } catch (reason) {
      if (!request.signal.aborted) problem.value = messageFrom(reason, '无法播放相邻音轨。')
    }
  }

  function ended() {
    if (!element.value?.ended) return
    playing.value = false
    finished.value = true
    time()
    void recorder?.record(element.value)
    if (current.value && context.value?.nextId) void openNeighbor(current.value.id, context.value.nextId)
  }

  function pause() {
    nextRequest?.abort()
    element.value?.pause()
    playing.value = false
  }

  function toggle() {
    if (!current.value || !element.value) return
    if (!element.value.paused) pause()
    else if (failed.value || element.value.ended) {
      start(current.value, context.value, element.value.ended ? 0 : position.value)
    } else {
      nextRequest?.abort()
      void playElement()
    }
  }

  function clear(persist = true) {
    nextRequest?.abort()
    generation++
    const player = element.value
    const saved = recorder?.close(player, persist)
    recorder = undefined
    current.value = null
    context.value = null
    desired = null
    position.value = 0
    duration.value = 0
    playing.value = false
    loading.value = false
    failed.value = false
    finished.value = false
    problem.value = ''
    if (player?.hasAttribute('src')) {
      player.pause()
      player.removeAttribute('src')
      player.load()
    }
    return saved
  }

  function pagehide() { void recorder?.record(element.value) }
  onMounted(() => window.addEventListener('pagehide', pagehide))
  onBeforeUnmount(() => {
    window.removeEventListener('pagehide', pagehide)
    void clear()
  })

  return { current, context, position, duration, playing, loading, failed, finished, problem, rate, seekRevision,
    updateContext, setRate, seek, time, metadata, start, onPlaying, onPause, onSeek, fail, ended, openNeighbor,
    pause, toggle, clear }
}

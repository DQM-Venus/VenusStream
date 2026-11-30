import { computed, onBeforeUnmount, shallowRef, watch, watchEffect, type Ref } from 'vue'
import { getVideoSubtitles, messageFrom, type CaptionCue, type MediaItem, type Track } from './api'
import { codecLabel } from './format'
import { matchVideoTrack, type TrackChoice } from './videoPreferences'

const windowSeconds = 60
const lookAheadSeconds = 15
const formats: Record<string, string> = {
  subrip: 'SRT', ass: 'ASS', ssa: 'SSA', webvtt: 'WebVTT', mov_text: 'MP4 文本', text: '文本',
}

export function useVideoSubtitles(item: MediaItem, video: Readonly<Ref<HTMLVideoElement | null>>, timeline: {
  time: Readonly<Ref<number>>
  offset: Readonly<Ref<number>>
  duration: Readonly<Ref<number>>
  started: Readonly<Ref<boolean>>
}) {
  const options = (item.metadata?.subtitleTracks ?? []).flatMap((track, index) => {
    if (track.streamIndex == null) return []
    const format = track.codec && formats[track.codec]
    return [{
      id: track.streamIndex,
      label: subtitleLabel(track, index, format || codecLabel(track.codec)) + (format ? '' : '（外部播放）'),
      supported: Boolean(format),
      defaultTrack: track.defaultTrack,
    }]
  })
  const supported = options.filter(option => option.supported)
  const defaultId = (supported.find(option => option.defaultTrack) ?? supported[0])?.id ?? null
  const selected = shallowRef<number | null>(defaultId)
  const sourceTracks = item.metadata?.subtitleTracks ?? []
  function applyPreference(choice: TrackChoice | 'off') {
    const matched = choice === 'off' ? null : matchVideoTrack(
      sourceTracks.filter(track => supported.some(option => option.id === track.streamIndex)), choice)
    selected.value = choice === 'off' ? null : matched?.streamIndex ?? defaultId
  }
  function preference() {
    return selected.value == null ? (supported.length ? 'off' as const : undefined)
      : sourceTracks.find(track => track.streamIndex === selected.value)
  }
  const windows = shallowRef(new Map<number, CaptionCue[]>())
  const requests = new Map<number, AbortController>()
  const current = computed(() => {
    const duration = timeline.duration.value
    return Math.max(0, Math.floor(Math.min(timeline.time.value, duration > 0 ? duration - .001 : Infinity) / windowSeconds))
  })
  const next = computed(() => {
    const boundary = (current.value + 1) * windowSeconds
    return timeline.time.value >= boundary - lookAheadSeconds
      && (timeline.duration.value === 0 || boundary < timeline.duration.value) ? current.value + 1 : null
  })
  const failed = shallowRef<{ window: number; reason: string } | null>(null)
  const error = computed(() => failed.value?.window === current.value ? failed.value.reason : '')
  const loading = computed(() => selected.value != null && timeline.started.value
    && !windows.value.has(current.value) && !error.value)
  let attached: HTMLVideoElement | undefined
  let native: TextTrack | undefined

  function cancelRequests() {
    for (const controller of requests.values()) controller.abort()
    requests.clear()
  }

  async function load(segment: number, stream: number) {
    if (windows.value.has(segment) || requests.has(segment)) return
    const controller = new AbortController()
    requests.set(segment, controller)
    try {
      const cues = await getVideoSubtitles(item.id, stream, segment, controller.signal)
      if (controller.signal.aborted) return
      const updated = new Map(windows.value).set(segment, cues)
      if (updated.size > 6) {
        const oldest = Array.from(updated.keys()).find(key => key !== current.value && key !== next.value)
        if (oldest !== undefined) updated.delete(oldest)
      }
      windows.value = updated
    } catch (reason) {
      if (!controller.signal.aborted && segment === current.value) {
        failed.value = { window: segment, reason: messageFrom(reason, '无法读取内嵌字幕。') }
      }
    } finally {
      if (requests.get(segment) === controller) requests.delete(segment)
    }
  }

  function select(event: Event) {
    const value = (event.target as HTMLSelectElement).value
    selected.value = value === '' ? null : Number(value)
  }

  function retry() {
    if (selected.value == null) return
    failed.value = null
    void load(current.value, selected.value)
  }

  watch(selected, () => {
    cancelRequests()
    windows.value = new Map()
    failed.value = null
  }, { flush: 'sync' })

  watch([timeline.started, selected, current, next], ([started, stream, segment, upcoming]) => {
    for (const [key, controller] of requests) {
      if (started && stream != null && (key === segment || key === upcoming)) continue
      controller.abort()
      requests.delete(key)
    }
    if (!started || stream == null) return
    if (failed.value?.window !== segment) void load(segment, stream)
    if (upcoming != null) void load(upcoming, stream)
  }, { immediate: true })

  function sync() {
    const element = video.value
    if (!element) return
    if (!timeline.started.value || selected.value == null || typeof VTTCue !== 'function') {
      if (native) {
        clearCues(native)
        native.mode = 'disabled'
      }
      return
    }
    if (attached !== element || !native) {
      attached = element
      native = element.addTextTrack('subtitles', '内嵌字幕')
    }
    const track = native
    clearCues(track)
    const offset = timeline.offset.value
    const seen = new Set<string>()
    for (const window of windows.value.values()) {
      for (const cue of window) {
        if (cue.endMs == null) continue
        const start = Math.max(0, cue.startMs / 1000 - offset)
        const end = cue.endMs / 1000 - offset
        if (end <= start) continue
        const key = cue.startMs + '/' + cue.endMs + '/' + cue.text
        if (seen.has(key)) continue
        seen.add(key)
        const text = cue.text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
        track.addCue(new VTTCue(start, end, text))
      }
    }
    track.mode = 'showing'
  }

  watchEffect(sync, { flush: 'post' })
  onBeforeUnmount(cancelRequests)

  return { options, hasSupported: supported.length > 0, selected, error, loading, select, retry, sync, applyPreference, preference }
}

function clearCues(track: TextTrack) {
  track.mode = 'hidden'
  for (const cue of Array.from(track.cues ?? [])) track.removeCue(cue)
}

function subtitleLabel(track: Track, index: number, format: string) {
  const language = track.language && track.language !== 'und' ? track.language : null
  return (track.title || language || ('字幕 ' + (index + 1))) + ' · ' + format
}

import { computed, shallowRef, type InjectionKey } from 'vue'
import { getCaptions, messageFrom, type CaptionCue, type CaptionTrack } from './api'

const preferenceKey = 'venus-audio-captions'
export const captionLibraryKey: InjectionKey<ReturnType<typeof createCaptionLibrary>> = Symbol('音频字幕')

function createSource(id: string) {
  const tracks = shallowRef<CaptionTrack[]>([])
  const selected = shallowRef('')
  const cues = shallowRef<CaptionCue[]>([])
  const pending = shallowRef(false)
  const error = shallowRef('')
  let request: AbortController | undefined
  let initialized = false

  const ends = computed(() => {
    let latest = -Infinity
    return cues.value.map(cue => {
      latest = Math.max(latest, cue.endMs ?? Infinity)
      return latest
    })
  })

  function frame(seconds: number) {
    const time = Math.round(Math.max(0, seconds) * 1000)
    const rows = cues.value
    let low = 0
    let high = rows.length
    while (low < high) {
      const middle = (low + high) >>> 1
      if (rows[middle]!.startMs <= time) low = middle + 1
      else high = middle
    }
    const active: number[] = []
    for (let index = low - 1; index >= 0 && ends.value[index]! > time; index--) {
      const end = rows[index]!.endMs
      if (end === null || end > time) active.push(index)
    }
    active.reverse()
    return {
      active,
      anchor: active[0] ?? Math.max(0, low - 1),
      current: active.map(index => rows[index]!.text).join('\n'),
      next: rows[low]?.text || '',
    }
  }

  async function load() {
    request?.abort()
    const track = selected.value
    cues.value = []
    pending.value = Boolean(track)
    error.value = ''
    if (!track) return
    const controller = new AbortController()
    request = controller
    try {
      const result = await getCaptions(id, track, controller.signal)
      if (!controller.signal.aborted) cues.value = result
    } catch (reason) {
      if (!controller.signal.aborted) error.value = messageFrom(reason, '无法加载字幕。')
    } finally {
      if (!controller.signal.aborted) pending.value = false
    }
  }

  function setTracks(options: CaptionTrack[]) {
    tracks.value = options
    if (initialized && (!selected.value || options.some(track => track.id === selected.value))) return
    if (!options.length && !initialized) return
    initialized = true
    selected.value = localStorage.getItem(preferenceKey) === 'off' ? '' : options[0]?.id || ''
    void load()
  }

  function choose(track: string) {
    if (track && !tracks.value.some(option => option.id === track)) return
    selected.value = track
    localStorage.setItem(preferenceKey, track ? 'on' : 'off')
    void load()
  }

  function dispose() { request?.abort() }

  return { tracks, selected, cues, pending, error, frame, setTracks, choose, load, dispose }
}

export type CaptionSource = ReturnType<typeof createSource>

export function createCaptionLibrary() {
  const sources = new Map<string, CaptionSource>()

  function forMedia(id: string) {
    const existing = sources.get(id)
    if (existing) return existing
    const source = createSource(id)
    sources.set(id, source)
    return source
  }

  function retain(...ids: (string | null | undefined)[]) {
    for (const [id, source] of sources) {
      if (ids.includes(id)) continue
      source.dispose()
      sources.delete(id)
    }
  }

  return { forMedia, retain }
}

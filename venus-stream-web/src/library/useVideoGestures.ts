import { computed, onBeforeUnmount, onMounted, shallowRef, watch, type Ref } from 'vue'

const jumpSeconds = 15
const holdDelay = 450
const doubleTapDelay = 320
const moveLimit = 14
export const videoSpeeds = [.5, .75, 1, 1.25, 1.5, 1.75, 2]

export function useVideoGestures(video: Readonly<Ref<HTMLVideoElement | null>>, enabled: Readonly<Ref<boolean>>,
  actions: { seekRelative: (seconds: number) => void; toggle: () => void; toggleMute: () => void; toggleFullscreen: () => void }) {
  const rate = shallowRef(1)
  const boosted = shallowRef(false)
  const jumpNotice = shallowRef('')
  const notice = computed(() => boosted.value ? '2× 播放' : jumpNotice.value)
  let press: { id: number; x: number; y: number; type: string; at: number } | undefined
  let lastTap: { side: number; x: number; y: number; type: string; at: number } | undefined
  let holdTimer: number | undefined
  let noticeTimer: number | undefined

  function syncRate() {
    const player = video.value
    if (!player) return
    player.defaultPlaybackRate = rate.value
    player.playbackRate = boosted.value ? 2 : rate.value
  }

  function selectRate(event: Event) {
    rate.value = Number((event.target as HTMLSelectElement).value)
    syncRate()
  }

  function jump(side: number) {
    actions.seekRelative(side * jumpSeconds)
    jumpNotice.value = side < 0 ? '后退 15 秒' : '快进 15 秒'
    window.clearTimeout(noticeTimer)
    noticeTimer = window.setTimeout(() => { jumpNotice.value = '' }, 800)
  }

  function finishPress() {
    window.clearTimeout(holdTimer)
    press = undefined
    if (boosted.value) {
      boosted.value = false
      syncRate()
    }
  }

  function cancel() {
    finishPress()
    lastTap = undefined
  }

  function pointerDown(event: PointerEvent) {
    if (!enabled.value) return
    if (!event.isPrimary) {
      cancel()
      return
    }
    if (event.button !== 0) return
    press = { id: event.pointerId, x: event.clientX, y: event.clientY, type: event.pointerType, at: performance.now() }
    video.value?.setPointerCapture(event.pointerId)
    holdTimer = window.setTimeout(() => {
      if (!press || video.value?.paused) return
      lastTap = undefined
      boosted.value = true
      syncRate()
    }, holdDelay)
  }

  function pointerMove(event: PointerEvent) {
    if (press?.id === event.pointerId && Math.hypot(event.clientX - press.x, event.clientY - press.y) > moveLimit) cancel()
  }

  function pointerUp(event: PointerEvent) {
    if (press?.id !== event.pointerId) return
    const at = performance.now()
    const wasHold = boosted.value || at - press.at >= holdDelay
    const moved = Math.hypot(event.clientX - press.x, event.clientY - press.y) > moveLimit
    finishPress()
    const player = video.value
    if (wasHold || moved || !player) {
      lastTap = undefined
      return
    }
    const bounds = player.getBoundingClientRect()
    const x = event.clientX
    const y = event.clientY
    const side = x < bounds.left + bounds.width / 2 ? -1 : 1
    if (lastTap?.side === side && lastTap.type === event.pointerType && at - lastTap.at <= doubleTapDelay
      && Math.hypot(x - lastTap.x, y - lastTap.y) <= moveLimit * 2) {
      lastTap = undefined
      jump(side)
    } else {
      lastTap = { side, x, y, type: event.pointerType, at }
    }
  }

  function lostCapture(event: PointerEvent) {
    if (press?.id === event.pointerId) cancel()
  }

  function contextMenu(event: MouseEvent) {
    if (press && (press.type !== 'mouse' || boosted.value)) event.preventDefault()
  }

  function keydown(event: KeyboardEvent) {
    if (!enabled.value || event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey || event.isComposing
      || (event.target instanceof Element && event.target.closest('input, select, textarea, button, a, [contenteditable]'))) return
    const player = video.value
    if (!player) return
    const key = event.key.toLowerCase()
    if (![' ', 'k', 'arrowleft', 'j', 'arrowright', 'l', 'arrowup', 'arrowdown', 'm', 'f'].includes(key)) return
    event.preventDefault()
    if (key === 'arrowup' || key === 'arrowdown') {
      player.volume = Math.max(0, Math.min(1, player.volume + (key === 'arrowup' ? .1 : -.1)))
    } else if (!event.repeat) {
      if (key === ' ' || key === 'k') actions.toggle()
      else if (key === 'arrowleft' || key === 'j') jump(-1)
      else if (key === 'arrowright' || key === 'l') jump(1)
      else if (key === 'm') actions.toggleMute()
      else actions.toggleFullscreen()
    }
  }

  function visibilityChanged() {
    if (document.hidden) cancel()
  }

  watch(enabled, active => { if (!active) cancel() })
  onMounted(() => {
    window.addEventListener('blur', cancel)
    document.addEventListener('visibilitychange', visibilityChanged)
  })
  onBeforeUnmount(() => {
    cancel()
    window.clearTimeout(noticeTimer)
    window.removeEventListener('blur', cancel)
    document.removeEventListener('visibilitychange', visibilityChanged)
  })

  return { rate, notice, syncRate, selectRate, jump, pointerDown, pointerMove, pointerUp, cancel, lostCapture, contextMenu, keydown }
}

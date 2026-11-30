import { computed, onBeforeUnmount, onMounted, shallowRef, watch, type Ref } from 'vue'

type Mode = 'inline' | 'shell' | 'video' | 'page'
type Direction = 'landscape' | 'portrait'
type WebkitDocument = Document & {
  webkitFullscreenElement?: Element
  webkitFullscreenEnabled?: boolean
  webkitExitFullscreen?: () => void
}
type WebkitElement = HTMLElement & { webkitRequestFullscreen?: () => void }
type WebkitVideo = HTMLVideoElement & {
  webkitEnterFullscreen?: () => void
  webkitExitFullscreen?: () => void
  webkitDisplayingFullscreen?: boolean
  webkitSupportsFullscreen?: boolean
}

export function useVideoFullscreen(shell: Readonly<Ref<HTMLElement | null>>,
  video: Readonly<Ref<HTMLVideoElement | null>>, playing: Readonly<Ref<boolean>>) {
  const mode = shallowRef<Mode>('inline')
  const immersive = computed(() => mode.value === 'shell' || mode.value === 'page')
  const direction = shallowRef<Direction | null>(null)
  const controlsVisible = shallowRef(true)
  const fullscreenDocument = document as WebkitDocument
  const fullscreenElement = () => document.fullscreenElement ?? fullscreenDocument.webkitFullscreenElement
  const orientation = screen.orientation as (ScreenOrientation & { lock?: (value: Direction) => Promise<void> }) | undefined
  let entering = false
  let hideTimer: number | undefined

  function revealControls() {
    if (!immersive.value) return
    controlsVisible.value = true
    window.clearTimeout(hideTimer)
    if (playing.value) hideTimer = window.setTimeout(() => { controlsVisible.value = false }, 3000)
  }

  function resetDirection() {
    if (direction.value !== null) orientation?.unlock?.()
    direction.value = null
  }

  function syncFullscreen() {
    const element = fullscreenElement()
    const player = video.value as WebkitVideo | null
    if (element && element === shell.value) mode.value = 'shell'
    else if ((element && element === player) || player?.webkitDisplayingFullscreen) mode.value = 'video'
    else if (mode.value === 'shell' || mode.value === 'video') {
      mode.value = 'inline'
      resetDirection()
    }
  }

  function requestElement(element: WebkitElement) {
    try {
      if (element.requestFullscreen && document.fullscreenEnabled !== false) {
        return element.requestFullscreen({ navigationUI: 'hide' }).then(() => {
          syncFullscreen()
          return fullscreenElement() === element
        }, () => false)
      }
      if (element.webkitRequestFullscreen && fullscreenDocument.webkitFullscreenEnabled !== false) {
        element.webkitRequestFullscreen()
        syncFullscreen()
        return true
      }
    } catch {
      // 有些浏览器只允许视频元素进入全屏。
    }
    return false
  }

  async function enterFullscreen() {
    const element = shell.value
    const player = video.value as WebkitVideo | null
    if (!element || entering || mode.value !== 'inline') return
    entering = true
    try {
      const shellRequest = requestElement(element)
      if (shellRequest && await shellRequest) return
      if (shell.value !== element) return
      const videoRequest = player && requestElement(player)
      if (videoRequest && await videoRequest) return
      if (shell.value !== element) return
      if (player?.webkitEnterFullscreen && player.webkitSupportsFullscreen !== false) {
        try {
          player.webkitEnterFullscreen()
          mode.value = 'video'
          return
        } catch {
          // 系统拒绝全屏时保留网页内放大。
        }
      }
      mode.value = 'page'
    } finally {
      entering = false
    }
  }

  async function exitFullscreen() {
    const element = fullscreenElement()
    try {
      if (element && (element === shell.value || element === video.value)) {
        if (document.fullscreenElement) await document.exitFullscreen()
        else fullscreenDocument.webkitExitFullscreen?.()
      } else if (mode.value === 'video') {
        (video.value as WebkitVideo | null)?.webkitExitFullscreen?.()
      }
    } catch {
      // 浏览器也可能已通过返回键退出全屏。
    }
    mode.value = 'inline'
    syncFullscreen()
    if (mode.value === 'inline') resetDirection()
  }

  function toggleFullscreen() {
    void (mode.value === 'inline' ? enterFullscreen() : exitFullscreen())
  }

  async function rotate() {
    const current = direction.value ?? (matchMedia('(orientation: landscape)').matches ? 'landscape' : 'portrait')
    const requested = current === 'portrait' ? 'landscape' : 'portrait'
    await enterFullscreen()
    if (mode.value === 'inline') return
    direction.value = requested
    try {
      if (mode.value !== 'page') await orientation?.lock?.(requested)
    } catch {
      // 浏览器无法锁定方向时，由播放器布局完成旋转。
    }
    revealControls()
  }

  function beginNativeFullscreen() {
    mode.value = 'video'
  }

  function endNativeFullscreen() {
    if (mode.value !== 'video') return
    mode.value = 'inline'
    resetDirection()
  }

  function escapePage(event: KeyboardEvent) {
    if (event.key === 'Escape' && mode.value === 'page') void exitFullscreen()
  }

  watch([immersive, playing], () => {
    window.clearTimeout(hideTimer)
    revealControls()
  })
  onMounted(() => {
    document.addEventListener('fullscreenchange', syncFullscreen)
    document.addEventListener('webkitfullscreenchange', syncFullscreen)
    video.value?.addEventListener('webkitbeginfullscreen', beginNativeFullscreen)
    video.value?.addEventListener('webkitendfullscreen', endNativeFullscreen)
    window.addEventListener('keydown', escapePage)
  })
  onBeforeUnmount(() => {
    window.clearTimeout(hideTimer)
    document.removeEventListener('fullscreenchange', syncFullscreen)
    document.removeEventListener('webkitfullscreenchange', syncFullscreen)
    video.value?.removeEventListener('webkitbeginfullscreen', beginNativeFullscreen)
    video.value?.removeEventListener('webkitendfullscreen', endNativeFullscreen)
    window.removeEventListener('keydown', escapePage)
    if (mode.value !== 'inline') void exitFullscreen()
  })

  return { mode, immersive, direction, controlsVisible, revealControls, toggleFullscreen, rotate }
}

import { onBeforeUnmount, shallowRef, type InjectionKey } from 'vue'
import { createCaptionVideoPicture } from './captionVideoPicture'

type DocumentPictureInPicture = {
  requestWindow(options: { width: number; height: number }): Promise<Window>
}

export const captionWindowKey: InjectionKey<ReturnType<typeof useCaptionWindow>> = Symbol('字幕小窗')

export function useCaptionWindow(setPlaying: (value: boolean) => void) {
  const mode = shallowRef<'closed' | 'inline' | 'desktop' | 'video'>('closed')
  const target = shallowRef<HTMLElement | null>(null)
  const notice = shallowRef('')
  const api = (window as Window & { documentPictureInPicture?: DocumentPictureInPicture }).documentPictureInPicture
  const desktopAvailable = window.isSecureContext && typeof api?.requestWindow === 'function'
  let pipWindow: Window | null = null
  let opener: Element | null = null
  let generation = 0
  const video = createCaptionVideoPicture(() => {
    if (mode.value === 'video') dismiss()
  }, playing => {
    if (mode.value === 'video') setPlaying(playing)
  })
  const videoAvailable = shallowRef(video.available)

  function close() {
    generation++
    const previous = pipWindow
    pipWindow = null
    opener = null
    mode.value = 'closed'
    target.value = null
    notice.value = ''
    video.exit()
    previous?.close()
  }

  function dismiss() {
    const trigger = opener
    close()
    if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true })
  }

  function openInline(trigger = document.activeElement) {
    close()
    opener = trigger
    mode.value = 'inline'
  }

  async function openVideo(trigger = document.activeElement) {
    if (mode.value === 'video') {
      dismiss()
      return
    }
    close()
    const pending = generation
    const opened = await video.open()
    if (pending !== generation) return
    if (opened) {
      opener = trigger
      mode.value = 'video'
    } else if (opened === null) {
      notice.value = '字幕画面正在准备，请再试一次。'
    } else {
      videoAvailable.value = false
      openInline(trigger)
      notice.value = '浏览器未能打开画中画，已显示站内字幕小窗。'
    }
  }

  function copyStyles(doc: Document) {
    for (const style of document.head.querySelectorAll<HTMLLinkElement | HTMLStyleElement>('link[rel="stylesheet"], style')) {
      const copy = doc.importNode(style, true)
      if (style.tagName === 'LINK') (copy as HTMLLinkElement).href = (style as HTMLLinkElement).href
      doc.head.append(copy)
    }
  }

  async function openDesktop(trigger = document.activeElement) {
    if (!desktopAvailable || !api) {
      openInline(trigger)
      return
    }
    if (pipWindow && !pipWindow.closed) return
    if (mode.value === 'video') close()
    const request = ++generation
    notice.value = ''
    let created: Window | undefined
    try {
      created = await api.requestWindow({ width: 420, height: 188 })
      if (request !== generation) {
        created.close()
        return
      }
      pipWindow = created
      opener = trigger
      const doc = created.document
      doc.documentElement.lang = 'zh-CN'
      doc.title = 'VenusStream 字幕'
      doc.body.classList.add('caption-desktop-document')
      copyStyles(doc)
      const mount = doc.createElement('div')
      doc.body.append(mount)
      const windowRef = created
      created.addEventListener('pagehide', () => {
        if (pipWindow !== windowRef) return
        pipWindow = null
        dismiss()
      }, { once: true })
      target.value = mount
      mode.value = 'desktop'
    } catch {
      created?.close()
      if (request !== generation) return
      openInline(trigger)
      notice.value = '桌面置顶未能打开，已显示站内字幕小窗。'
    }
  }

  function focusPage() {
    if (mode.value === 'desktop') window.focus()
  }

  onBeforeUnmount(() => { close(); video.release() })
  return { mode, target, notice, desktopAvailable, videoAvailable, updateVideo: video.update,
    openInline, openDesktop, openVideo, close, dismiss, focusPage }
}

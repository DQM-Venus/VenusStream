type PictureFrame = { text: string; playing: boolean }

export function createCaptionVideoPicture(onClose: () => void, setPlaying: (value: boolean) => void) {
  const available = document.pictureInPictureEnabled === true
    && typeof HTMLVideoElement.prototype.requestPictureInPicture === 'function'
    && typeof HTMLCanvasElement.prototype.captureStream === 'function'
  let surface: {
    canvas: HTMLCanvasElement; context: CanvasRenderingContext2D; track: CanvasCaptureMediaStreamTrack; video: HTMLVideoElement
  } | undefined
  let last: string | null = null
  let request = 0
  let frame: PictureFrame | null = null

  function openInBrowser() {
    return Boolean(surface && surface.video === document.pictureInPictureElement)
  }

  function prepare() {
    if (surface || !available) return
    const canvas = document.createElement('canvas')
    canvas.width = 640
    canvas.height = 320
    const context = canvas.getContext('2d', { alpha: false })
    if (!context) return
    const manual = typeof globalThis.CanvasCaptureMediaStreamTrack?.prototype.requestFrame === 'function'
    const stream = canvas.captureStream(manual ? 0 : 6)
    const track = stream.getVideoTracks()[0] as CanvasCaptureMediaStreamTrack | undefined
    if (!track) return
    const video = document.createElement('video')
    video.muted = true
    video.playsInline = true
    video.tabIndex = -1
    video.setAttribute('aria-hidden', 'true')
    video.style.cssText = 'position:fixed;inset:auto auto 0 0;opacity:0;width:1px;height:1px;pointer-events:none'
    video.srcObject = stream
    video.addEventListener('leavepictureinpicture', () => {
      if (surface?.video !== video) return
      onClose()
      void video.play().catch(() => {})
    })
    video.addEventListener('play', () => {
      if (openInBrowser()) setPlaying(true)
    })
    video.addEventListener('pause', () => {
      if (openInBrowser()) setPlaying(false)
    })
    document.body.append(video)
    surface = { canvas, context, track, video }
    draw()
    void video.play().catch(() => {})
  }

  function draw() {
    if (!surface || !frame) return
    const { canvas, context, track } = surface
    const value = frame.text.trim().slice(0, 800)
    if (value === last) return
    last = value
    context.fillStyle = '#181b17'
    context.fillRect(0, 0, canvas.width, canvas.height)
    context.fillStyle = value ? '#f1f4ec' : '#b8c1b4'
    context.textAlign = 'center'
    context.textBaseline = 'middle'
    const text = value || '等待下一句'
    let size = 40
    let rows: string[] = []
    for (; size >= 25; size -= 3) {
      context.font = '600 ' + size + 'px "Microsoft YaHei UI", "Noto Sans CJK SC", sans-serif'
      rows = wrap(context, text, 570)
      if (rows.length <= 4) break
    }
    const shown = rows.slice(0, 4)
    if (rows.length > 4 && shown[3]) shown[3] = shown[3].slice(0, -2).trimEnd() + '…'
    const gap = Math.max(25, size) * 1.38
    shown.forEach((row, index) => {
      context.fillText(row, canvas.width / 2, canvas.height / 2 + (index - (shown.length - 1) / 2) * gap, 570)
    })
    track.requestFrame?.()
  }

  function update(value: PictureFrame | null) {
    frame = value
    if (!value) {
      release()
      return
    }
    if (!surface && value.playing) prepare()
    draw()
    if (openInBrowser() && surface) {
      if (value.playing && surface.video.paused) void surface.video.play().catch(() => {})
      else if (!value.playing && !surface.video.paused) surface.video.pause()
    }
  }

  function exit() {
    request++
    if (openInBrowser()) void document.exitPictureInPicture().catch(() => {})
  }

  function release() {
    exit()
    const previous = surface
    surface = undefined
    last = null
    if (!previous) return
    previous.track.stop()
    previous.video.pause()
    previous.video.srcObject = null
    previous.video.remove()
  }

  async function open() {
    try {
      prepare()
      const video = surface?.video
      if (!video) return false
      if (video.readyState < HTMLMediaElement.HAVE_METADATA) {
        await Promise.race([
          new Promise<void>(resolve => video.addEventListener('loadedmetadata', () => resolve(), { once: true })),
          new Promise<void>(resolve => window.setTimeout(resolve, 400)),
        ])
        if (video.readyState < HTMLMediaElement.HAVE_METADATA) return null
      }
      const generation = ++request
      await video.requestPictureInPicture()
      if (generation !== request) {
        if (openInBrowser()) void document.exitPictureInPicture().catch(() => {})
        return false
      }
      if (frame && !frame.playing) video.pause()
      return true
    } catch {
      return false
    }
  }

  return { available, update, open, exit, release }
}

function wrap(context: CanvasRenderingContext2D, text: string, limit: number) {
  const lines: string[] = []
  for (const paragraph of text.split('\n')) {
    let row = ''
    for (const character of Array.from(paragraph)) {
      if (row && context.measureText(row + character).width > limit) {
        lines.push(row.trim())
        row = ''
      }
      row += character
    }
    lines.push(row.trim())
  }
  return lines
}

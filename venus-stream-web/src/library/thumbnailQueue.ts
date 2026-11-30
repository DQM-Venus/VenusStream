type Listener = (image: string) => void

interface Preview {
  url: string
  listeners: Set<Listener>
  controller?: AbortController
  retry?: ReturnType<typeof setTimeout>
  firstRequest: number
  image: string
}

const previews = new Map<string, Preview>()
const waiting = new Set<Preview>()
const visibility = new Map<Element, (visible: boolean) => void>()
let observer: IntersectionObserver | undefined
let active = 0

function drain() {
  for (const preview of waiting) {
    if (active >= 4) return
    waiting.delete(preview)
    void load(preview)
  }
}

function retryAfter(header: string | null) {
  if (!header) return 3000
  const numeric = Number(header)
  const delay = Number.isFinite(numeric) ? numeric * 1000 : Date.parse(header) - Date.now()
  return Number.isFinite(delay) ? Math.max(1000, delay) : 3000
}

async function load(preview: Preview) {
  const controller = new AbortController()
  preview.controller = controller
  preview.firstRequest ||= Date.now()
  active++
  let retry = 0
  try {
    const response = await fetch(preview.url, { signal: controller.signal })
    if (response.status === 202 || response.status === 503) {
      retry = retryAfter(response.headers.get('Retry-After'))
    } else if (response.ok) {
      const blob = await response.blob()
      if (!controller.signal.aborted) {
        preview.image = URL.createObjectURL(blob)
        for (const listener of preview.listeners) listener(preview.image)
      }
    }
  } catch {
    retry = 6000
  } finally {
    active--
    preview.controller = undefined
    if (retry && !controller.signal.aborted && Date.now() + retry - preview.firstRequest <= 300_000) {
      preview.retry = setTimeout(() => {
        preview.retry = undefined
        waiting.add(preview)
        drain()
      }, retry)
    }
    drain()
  }
}

function subscribe(url: string, listener: Listener) {
  let preview = previews.get(url)
  if (!preview) {
    preview = { url, listeners: new Set(), firstRequest: 0, image: '' }
    previews.set(url, preview)
    waiting.add(preview)
  }
  const entry = preview
  entry.listeners.add(listener)
  if (entry.image) listener(entry.image)
  drain()
  return () => {
    entry.listeners.delete(listener)
    if (entry.listeners.size) return
    previews.delete(url)
    waiting.delete(entry)
    clearTimeout(entry.retry)
    entry.controller?.abort()
    if (entry.image) URL.revokeObjectURL(entry.image)
  }
}

export function observeThumbnail(element: Element, url: string, listener: Listener) {
  let release: (() => void) | undefined
  let received = false
  observer ||= typeof IntersectionObserver !== 'undefined' ? new IntersectionObserver(entries => {
    for (const entry of entries) visibility.get(entry.target)?.(entry.isIntersecting)
  }) : undefined
  const onVisibility = (visible: boolean) => {
    if (visible && !release) {
      release = subscribe(url, image => {
        received = true
        listener(image)
      })
    } else if (!visible && !received) {
      release?.()
      release = undefined
    }
  }
  visibility.set(element, onVisibility)
  if (observer) observer.observe(element)
  else onVisibility(true)

  return () => {
    observer?.unobserve(element)
    visibility.delete(element)
    release?.()
  }
}

import { onMounted, onUnmounted, shallowRef, watch } from 'vue'
import { browse, getScan, messageFrom, startScan, type CatalogPage, type Order, type ScanStatus, type Sort } from './api'

interface Options {
  folder: string
  query: string
  page: number
  visible: boolean
}

export function useLibrary(options: Options, sort: { value: Sort }, order: { value: Order }) {
  const data = shallowRef<CatalogPage | null>(null)
  const scan = shallowRef<ScanStatus | null>(null)
  const searching = shallowRef(true)
  const starting = shallowRef(false)
  const error = shallowRef('')
  const scanError = shallowRef('')
  const scanController = new AbortController()
  let searchController: AbortController | undefined
  let timer: ReturnType<typeof setTimeout> | undefined
  let readingScan = false

  async function load() {
    searchController?.abort()
    const controller = new AbortController()
    searchController = controller
    searching.value = true
    error.value = ''
    try {
      const result = await browse(options.folder, options.query, options.page, sort.value, order.value, controller.signal)
      if (!controller.signal.aborted) data.value = result
    } catch (reason) {
      if (!controller.signal.aborted) {
        data.value = null
        error.value = messageFrom(reason, '无法读取影片目录。')
      }
    } finally {
      if (!controller.signal.aborted) searching.value = false
    }
  }

  async function refreshScan() {
    if (readingScan || scanController.signal.aborted) return
    clearTimeout(timer)
    readingScan = true
    try {
      const previous = scan.value
      const result = await getScan(scanController.signal)
      scan.value = result
      scanError.value = ''
      if (options.visible && result.state === 'complete' && previous
        && (previous.state === 'running' || previous.id !== result.id)) {
        await load()
      }
    } catch (reason) {
      if (!scanController.signal.aborted) {
        scanError.value = messageFrom(reason, '无法读取扫描状态。')
      }
    } finally {
      readingScan = false
      if (!scanController.signal.aborted && (options.visible || scan.value?.state === 'running')) {
        timer = setTimeout(refreshScan, scan.value?.state === 'running' ? 1000 : 5000)
      }
    }
  }

  async function rescan() {
    starting.value = true
    scanError.value = ''
    try {
      scan.value = await startScan(scanController.signal)
      clearTimeout(timer)
      await refreshScan()
    } catch (reason) {
      if (!scanController.signal.aborted) scanError.value = messageFrom(reason, '无法启动扫描。')
    } finally {
      if (!scanController.signal.aborted) starting.value = false
    }
  }

  watch(() => [options.folder, options.query, options.page], () => { data.value = null })
  watch(() => [options.folder, options.query, options.page, options.visible, sort.value, order.value], () => {
    if (options.visible) void load()
  })
  watch(() => options.visible, visible => { if (visible) void refreshScan() })
  function libraryChanged() { if (options.visible) void load() }
  onMounted(() => {
    if (options.visible) void load()
    void refreshScan()
    window.addEventListener('venus-library-changed', libraryChanged)
  })
  onUnmounted(() => {
    searchController?.abort()
    scanController.abort()
    clearTimeout(timer)
    window.removeEventListener('venus-library-changed', libraryChanged)
  })

  return { data, scan, searching, starting, error, scanError, load, rescan }
}

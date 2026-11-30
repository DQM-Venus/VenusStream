import { beginPlayback, messageFrom, savePlayback } from './api'

export function createPlaybackRecord(id: string, report: (error: string) => void,
  timeline?: () => { offset: number; duration: number | null; ready: boolean }) {
  let session: ReturnType<typeof beginPlayback> | null = null
  let sequence = 0
  let lastSaved = 0
  let closed = false

  function record(player: HTMLMediaElement | null) {
    if (!session || !player || !Number.isFinite(player.currentTime)) return Promise.resolve(false)
    const range = timeline?.()
    if (range && !range.ready) return Promise.resolve(false)
    const position = Math.round((player.currentTime + (range?.offset ?? 0)) * 1000)
    const seconds = range?.duration ?? player.duration
    const duration = Number.isFinite(seconds) && seconds > 0 ? Math.round(seconds * 1000) : null
    const ended = player.ended && (range === undefined || duration === null || position >= duration - 2000)
    const event = ++sequence
    lastSaved = Date.now()
    return session.then(value => savePlayback(value.id, event, position, duration, ended).then(() => true), () => false)
      .catch(reason => {
        if (!closed) report(messageFrom(reason, '无法保存播放进度。'))
        return false
      })
  }

  function start(player: HTMLMediaElement) {
    if (session || closed) return
    session = beginPlayback(id)
    void session.catch(reason => {
      session = null
      if (!closed) report(messageFrom(reason, '无法开始记录播放进度。'))
    })
    void record(player)
  }

  function tick(player: HTMLMediaElement) {
    if (!player.paused && Date.now() - lastSaved >= 10000) void record(player)
  }

  async function close(player: HTMLMediaElement | null, persist = true) {
    const saved = persist ? record(player) : Promise.resolve(false)
    closed = true
    if (await saved) window.dispatchEvent(new Event('venus-progress-saved'))
  }

  return { start, record, tick, close }
}

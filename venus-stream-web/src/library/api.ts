export interface Track {
  codec: string | null
  language: string | null
  title: string | null
  channels: number | null
  streamIndex?: number | null
  defaultTrack?: boolean
}

export interface MediaMetadata {
  durationSeconds: number | null
  videoCodec: string | null
  profile: string | null
  pixelFormat: string | null
  width: number | null
  height: number | null
  frameRate: number | null
  bitrate: number | null
  audioTracks: Track[]
  subtitleTracks: Track[]
  audio?: {
    codec: string | null
    sampleRate: number | null
    bitsPerSample: number | null
    channels: number | null
  } | null
}

export type MediaKind = 'audio' | 'video'

export interface MediaItem {
  id: string
  title: string
  format: string
  sizeBytes: number
  modifiedAt: number
  probeStatus: 'ready' | 'failed'
  metadata: MediaMetadata | null
  streamUrl: string
  kind: MediaKind
}

export interface CaptionTrack {
  id: string
  name: string
  format: 'vtt' | 'srt' | 'ass' | 'lrc'
  language: string
}

export interface CaptionCue {
  startMs: number
  endMs: number | null
  text: string
}

export interface AudioContext {
  folderId: string | null
  previousId: string | null
  nextId: string | null
  captions: CaptionTrack[]
}

export interface Session {
  configured: boolean
  username: string | null
  local: boolean
  csrf: string
}

export interface Crumb {
  id: string
  name: string
}

export interface CatalogEntry {
  id: string
  title: string
  kind: 'folder' | MediaKind
  format: string | null
  modifiedAt: number
  sizeBytes: number | null
  durationSeconds: number | null
  width: number | null
  height: number | null
  favorite: boolean
  positionMs: number | null
  watched: boolean
  path: Crumb[]
}

export type ShelfView = 'favorites' | 'continue' | 'history'
export type Sort = 'name' | 'modified' | 'size' | 'duration'
export type Order = 'asc' | 'desc'
export interface Page<T> {
  items: T[]
  total: number
  page: number
  size: number
}

export interface CatalogPage extends Page<CatalogEntry> {
  breadcrumbs: Crumb[]
  writable: boolean
  canSetScope: boolean
}

export interface MediaState {
  favorite: boolean
  positionMs: number
  durationMs: number | null
  watched: boolean
  source: 'web' | 'manual' | null
}

export interface ShelfItem extends Omit<MediaState, 'favorite'> {
  id: string
  mediaId: string
  title: string
  format: string
  kind: MediaKind
  available: boolean
  activityAt: number
}

export interface ScanStatus {
  state: 'idle' | 'unconfigured' | 'running' | 'complete' | 'failed'
  id: string | null
  startedAt: string | null
  finishedAt: string | null
  files: number
  failures: number
  missing: number
  message: string | null
}

let csrf = ''
const enc = encodeURIComponent
export const csrfHeader = () => csrf

export class ApiError extends Error {
  constructor(message: string, readonly status: number) {
    super(message)
  }
}

async function request<T>(path: string, fallback: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers)
  if (options.method && options.method !== 'GET') headers.set('X-CSRF-TOKEN', csrf)
  const response = await fetch(path, { ...options, headers })
  if (!response.ok) {
    if (response.status === 401 && !path.startsWith('/api/auth/')) {
      window.dispatchEvent(new Event('venus-session-expired'))
    }
    const problem = await response.json().catch(() => null)
    throw new ApiError(problem?.detail || problem?.message || fallback, response.status)
  }
  if (response.status === 204 || response.headers.get('Content-Length') === '0') return undefined as T
  return response.json()
}

const json = (method: string, value: unknown): RequestInit => ({
  method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(value),
})

export function acceptedMediaFormats(signal?: AbortSignal) {
  return request<string[]>('/api/library/formats', '无法读取上传格式。', { signal })
}

export interface CompatibleStream {
  id: string
  phase: 'queued' | 'encoding' | 'ready' | 'failed'
  quality: 'audio' | 'compatible' | 'economy'
  startMs: number
  continues: boolean
  playlistUrl: string | null
  error: string | null
  ahead?: number | null
  queueWaitMs?: number
  encoder?: string | null
  reason?: string | null
}

export interface VideoNeighbors {
  folder: { id: string; name: string } | null
  previous: { id: string; title: string } | null
  next: { id: string; title: string } | null
}

export function getVideoNeighbors(id: string, signal: AbortSignal) {
  return request<VideoNeighbors>('/api/media/' + enc(id) + '/neighbors', '无法读取同目录视频。', { signal })
}

export interface LibraryBackup { name: string; createdAt: string }
export interface RelinkEntry { id: string; title: string; path: string; kind: MediaKind }

export function listBackups(signal: AbortSignal) {
  return request<LibraryBackup[]>('/api/maintenance/backups', '无法读取备份。', { signal })
}

export function createBackup() {
  return request<LibraryBackup>('/api/maintenance/backups', '无法创建备份。', { method: 'POST' })
}

export function findRelinkEntries(kind: 'missing' | 'targets', query: string, signal: AbortSignal) {
  return request<RelinkEntry[]>('/api/maintenance/' + kind + '?query=' + enc(query), '无法读取媒体条目。', { signal })
}

export function relinkMedia(missingId: string, targetId: string) {
  return request<void>('/api/maintenance/relink', '无法关联文件。', json('POST', { missingId, targetId }))
}

const compatiblePath = (id: string, session?: string) => '/api/media/' + enc(id) + '/compatible'
  + (session === undefined ? '' : '/' + enc(session))

export function createCompatibleStream(id: string, quality: CompatibleStream['quality'], positionMs: number,
  audioStream: number | null) {
  return request<CompatibleStream>(compatiblePath(id), '无法准备兼容视频。',
    json('POST', { quality, positionMs, audioStream, copyVideo: false }))
}

export function compatibleStreamStatus(id: string, session: string, signal: AbortSignal) {
  return request<CompatibleStream>(compatiblePath(id, session), '无法读取兼容播放状态。', { signal })
}

export function cancelCompatibleStream(id: string, session: string) {
  return request<void>(compatiblePath(id, session), '无法关闭兼容播放会话。', { method: 'DELETE', keepalive: true })
}

export async function readSession() {
  const session = await request<Session>('/api/auth/session', '无法连接到 VenusStream。')
  csrf = session.csrf
  return session
}

export function setup(username: string, password: string) {
  return request<void>('/api/auth/setup', '无法创建账户。', json('POST', { username, password }))
}

export function login(username: string, password: string) {
  return request<void>('/api/auth/login', '用户名或密码不正确。', {
    method: 'POST', body: new URLSearchParams({ username, password }),
  })
}

export function logout() {
  return request<void>('/api/auth/logout', '无法退出登录。', { method: 'POST' })
}

export function browse(folder: string, query: string, page: number, sort: Sort, order: Order, signal: AbortSignal) {
  const params = new URLSearchParams({ page: String(page), sort, order })
  if (query) params.set('q', query)
  return request<CatalogPage>((query ? '/api/catalog' : '/api/folders/' + enc(folder)) + '?' + params,
    '无法读取影片目录。', { signal })
}

export function getMedia(id: string, signal: AbortSignal) {
  return request<MediaItem>('/api/media/' + enc(id), '无法读取媒体详情。', { signal })
}

export function getAudioContext(id: string, signal: AbortSignal) {
  return request<AudioContext>('/api/media/' + enc(id) + '/audio', '无法读取音频目录与字幕。', { signal })
}

export function getCaptions(id: string, track: string, signal: AbortSignal) {
  return request<CaptionCue[]>('/api/media/' + enc(id) + '/captions/' + enc(track), '无法读取字幕。', { signal })
}

export function getVideoSubtitles(id: string, stream: number, window: number, signal: AbortSignal) {
  return request<CaptionCue[]>('/api/media/' + enc(id) + '/video-subtitles/' + stream + '?window=' + window,
    '无法读取内嵌字幕。', { signal })
}

export function getScan(signal: AbortSignal) {
  return request<ScanStatus>('/api/library/scan', '无法读取扫描状态。', { signal })
}

export function startScan(signal: AbortSignal) {
  return request<ScanStatus>('/api/library/scan', '无法启动扫描。', { ...json('POST', {}), signal })
}

export function setScope(folderId: string) {
  return request<void>('/api/storage/scope', '无法设置可写文件夹。', json('PUT', { folderId }))
}

export function mkdir(folder: string, name: string) {
  return request<Crumb>('/api/folders/' + enc(folder) + '/children', '无法创建文件夹。', json('POST', { name }))
}

export async function publishUpload(rawUrl: string) {
  const url = new URL(rawUrl, location.href)
  if (url.origin !== location.origin || !/^\/api\/uploads\/[0-9a-f-]{36}$/i.test(url.pathname)) {
    throw new Error('上传地址无效。')
  }
  return request<void>(url.pathname + '/complete', '无法完成上传。', { method: 'POST' })
}

export function requestTicket(id: string, signal: AbortSignal) {
  return request<{ url: string; expiresAt: number }>('/api/media/' + enc(id) + '/ticket',
    '无法获取外部播放地址。', { method: 'POST', signal })
}

export function setFavorite(id: string, favorite: boolean) {
  return request<void>('/api/me/favorites/' + enc(id), '无法更新收藏。', { method: favorite ? 'PUT' : 'DELETE' })
}

export function getMediaState(id: string, signal: AbortSignal) {
  return request<MediaState>('/api/me/media/' + enc(id), '无法读取观看状态。', { signal })
}

export function getShelf(view: ShelfView, page: number, signal: AbortSignal) {
  return request<Page<ShelfItem>>('/api/me/' + view + '?page=' + page, '无法读取观看列表。', { signal })
}

export function beginPlayback(id: string) {
  return request<{ id: string }>('/api/me/media/' + enc(id) + '/playback', '无法开始记录观看进度。', { method: 'POST' })
}

export function savePlayback(id: string, seq: number, positionMs: number, durationMs: number | null, ended: boolean) {
  return request<void>('/api/me/playback/' + enc(id), '无法保存观看进度。', {
    ...json('PUT', { seq, positionMs, durationMs, ended }), keepalive: true,
  })
}

export function setProgress(id: string, positionMs: number, watched: boolean) {
  return request<void>('/api/me/media/' + enc(id) + '/progress', '无法更新观看记录。',
    json('PUT', { positionMs, watched }))
}

export function messageFrom(error: unknown, fallback: string) {
  return error instanceof Error && error.name !== 'TypeError' ? error.message : fallback
}

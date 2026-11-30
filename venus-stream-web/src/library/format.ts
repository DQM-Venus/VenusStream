export function formatDuration(seconds: number | null | undefined) {
  if (seconds == null) return '—'
  const whole = Math.round(seconds)
  const hours = Math.floor(whole / 3600)
  const minutes = Math.floor((whole % 3600) / 60)
  const rest = String(whole % 60).padStart(2, '0')
  return hours ? hours + ':' + String(minutes).padStart(2, '0') + ':' + rest : minutes + ':' + rest
}

export function formatBytes(bytes: number) {
  if (bytes < 1024) return bytes + ' B'
  const units = ['KiB', 'MiB', 'GiB', 'TiB']
  const index = Math.min(Math.floor(Math.log(bytes) / Math.log(1024)) - 1, units.length - 1)
  return (bytes / 1024 ** (index + 1)).toLocaleString('zh-CN', {
    maximumFractionDigits: 1,
  }) + ' ' + units[index]
}

export function formatFps(value: number | null | undefined) {
  return value == null ? '—' : value.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) + ' FPS'
}

export function codecLabel(codec: string | null | undefined) {
  if (!codec) return '—'
  if (codec === 'hevc') return 'HEVC'
  if (codec === 'h264') return 'H.264'
  return codec.toUpperCase()
}

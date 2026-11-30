import { shallowRef, watch } from 'vue'
import type { Track } from './api'

export type TrackChoice = Pick<Track, 'title' | 'language'>
export interface VideoTrackPreferences {
  audio?: TrackChoice
  subtitle?: TrackChoice | 'off'
}

const preferred = localStorage.getItem('venus-video-start-quality')
export const startQuality = shallowRef<'audio' | 'compatible' | 'economy'>(
  preferred === 'compatible' || preferred === 'economy' ? preferred : 'audio')
export const autoNextVideo = shallowRef(localStorage.getItem('venus-video-auto-next') !== 'false')
watch(startQuality, value => localStorage.setItem('venus-video-start-quality', value))
watch(autoNextVideo, value => localStorage.setItem('venus-video-auto-next', String(value)))

export function matchVideoTrack(tracks: Track[], choice: TrackChoice) {
  const language = choice.language && choice.language !== 'und' ? choice.language : null
  return tracks.find(track => track.streamIndex != null && choice.title && track.title === choice.title
    && (!language || track.language === language))
    ?? tracks.find(track => track.streamIndex != null && language && track.language === language)
}

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, provide, shallowRef, useTemplateRef, watch } from 'vue'
import { UserRound } from '@lucide/vue'
import AuthPanel from './AuthPanel.vue'
import ActionDisclosure from './library/ActionDisclosure.vue'
import CaptionWindowView from './library/CaptionWindowView.vue'
import FeedbackState from './library/FeedbackState.vue'
import LibraryView from './library/LibraryView.vue'
import LibraryMaintenance from './library/LibraryMaintenance.vue'
import MediaDetail from './library/MediaDetail.vue'
import MiniAudioPlayer from './library/MiniAudioPlayer.vue'
import PersonalShelf from './library/PersonalShelf.vue'
import { logout, messageFrom, readSession, type Session, type ShelfView } from './library/api'
import { captionLibraryKey, createCaptionLibrary } from './library/captionLibrary'
import { audioPlayerKey, useAudioPlayer } from './library/useAudioPlayer'
import { captionWindowKey, useCaptionWindow } from './library/useCaptionWindow'
import type { VideoTrackPreferences } from './library/videoPreferences'

const tabs = [
  { view: null, label: '目录' },
  { view: 'continue', label: '继续观看' },
  { view: 'favorites', label: '收藏' },
  { view: 'history', label: '观看历史' },
] as const
const params = shallowRef(new URLSearchParams(location.search))
const session = shallowRef<Session | null>(null)
const connectionError = shallowRef('')
const maintenance = shallowRef(false)
const workspace = useTemplateRef<HTMLElement>('workspace')
interface ReadingPosition { top: number; item?: string }
let restore: ReadingPosition | null = null
const mediaId = computed(() => params.value.get('media'))
const videoHandoff = shallowRef<{ id: string; preferences: VideoTrackPreferences } | null>(null)
const folder = computed(() => params.value.get('folder') || 'root')
const query = computed(() => params.value.get('q') || '')
const page = computed(() => {
  const value = Number(params.value.get('page'))
  return Number.isInteger(value) && value > 0 && value <= 2147483647 ? value : 0
})
const view = computed(() => tabs.find(tab => tab.view === params.value.get('view'))?.view || null)
const audioElement = useTemplateRef<HTMLAudioElement>('audio-element')
const audio = useAudioPlayer(audioElement, (from, to) => {
  if (mediaId.value !== from) return
  history.replaceState(history.state, '', address({ media: to }))
  window.scrollTo(0, 0)
  syncLocation({ top: 0 })
})
provide(audioPlayerKey, audio)
const audioId = computed(() => audio.current.value?.id)
const showAudioBar = computed(() => Boolean(session.value?.username && audioId.value && audioId.value !== mediaId.value))
const captionLibrary = createCaptionLibrary()
const captionWindow = useCaptionWindow(playing => {
  if (playing !== audio.playing.value && audio.current.value) audio.toggle()
})
const { mode: captionMode, target: captionTarget, notice: captionNotice } = captionWindow
provide(captionLibraryKey, captionLibrary)
provide(captionWindowKey, captionWindow)
const playingCaptions = computed(() => audioId.value ? captionLibrary.forMedia(audioId.value) : null)

watch([playingCaptions, audio.position, audio.playing, captionMode, () => playingCaptions.value?.selected.value,
  () => playingCaptions.value?.cues.value, () => playingCaptions.value?.tracks.value], ([source, position, playing, mode]) => {
  const enabled = source && (source.tracks.value.length || mode === 'video')
  captionWindow.updateVideo(enabled ? {
    text: source.selected.value ? source.frame(position).current : '字幕已关闭', playing,
  } : null)
}, { flush: 'post' })

watch([audioId, audio.context, mediaId, () => session.value?.username], ([active, context, displayed, username]) => {
  if (!username) {
    captionLibrary.retain()
    captionWindow.close()
    return
  }
  captionLibrary.retain(active, displayed)
  if (active && context) captionLibrary.forMedia(active).setTracks(context.captions)
  if (!active) captionWindow.close()
})

function openPlayingAudio() {
  if (!audioId.value) return
  captionWindow.focusPage()
  if (captionMode.value === 'inline') captionWindow.close()
  update({ media: audioId.value })
}

function setInactiveWindow(element: Element, inactive: boolean) {
  element.toggleAttribute('inert', inactive)
  if (inactive) element.setAttribute('aria-hidden', 'true')
  else element.removeAttribute('aria-hidden')
}

function focusInlineWindow(element: Element) {
  if (element instanceof HTMLElement) element.focus({ preventScroll: true })
}

function focusHeading() {
  const region = workspace.value?.querySelector('[data-route-active]')
  const heading = region?.querySelector<HTMLElement>('h1') || workspace.value
  heading?.focus({ preventScroll: true })
}

async function routeReady() {
  await nextTick()
  const region = workspace.value?.querySelector('[data-route-active][data-route-ready]')
  if (!region || !restore) return
  const { top, item } = restore
  restore = null
  const target = item && [...region.querySelectorAll<HTMLElement>('[data-return-focus]')]
    .find(node => node.dataset.returnFocus === item)
  if (target) target.focus({ preventScroll: true })
  else focusHeading()
  window.scrollTo(0, top)
}

function syncLocation(position: ReadingPosition) {
  restore = position
  params.value = new URLSearchParams(location.search)
  void routeReady()
}

function popLocation() {
  if (params.value.toString() === new URLSearchParams(location.search).toString()) return
  syncLocation(history.state?.reading || { top: 0 })
}

function address(changes: Record<string, string | number | null>) {
  const url = new URL(location.href)
  url.hash = ''
  for (const [key, value] of Object.entries(changes)) {
    if (value) url.searchParams.set(key, String(value))
    else url.searchParams.delete(key)
  }
  return url
}

function update(changes: Record<string, string | number | null>, item?: string, replace = false) {
  const url = address(changes)
  if (url.href === location.href) return
  if (replace) {
    history.replaceState({}, '', url)
  } else {
    const active = document.activeElement?.closest<HTMLElement>('[data-return-focus]')?.dataset.returnFocus
    history.replaceState({ ...history.state, reading: { top: window.scrollY, item: item || active } }, '')
    history.pushState({ fromLibrary: Boolean(changes.media) }, '', url)
  }
  window.scrollTo(0, 0)
  syncLocation({ top: 0 })
}

function folderAddress(id: string) {
  return { folder: id === 'root' ? null : id, view: null, q: null, page: null, media: null }
}

function showFolder(id = 'root', item?: string) {
  update(folderAddress(id), item)
}

function viewAddress(next: ShelfView | null): Record<string, string | number | null> {
  return next ? { view: next, page: null, media: null } : folderAddress(folder.value)
}

function navigate(event: MouseEvent, changes: Record<string, string | number | null>, item?: string) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  event.preventDefault()
  update(changes, item)
}

function openMedia(id: string, item: string) {
  update({ media: id }, item)
}

function openVideoNeighbor(id: string, preferences: VideoTrackPreferences) {
  videoHandoff.value = { id, preferences }
  history.replaceState(history.state, '', address({ media: id }))
  window.scrollTo(0, 0)
  syncLocation({ top: 0 })
}

function back(event: MouseEvent) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  event.preventDefault()
  if (history.state?.fromLibrary) {
    history.back()
  } else {
    update({ media: null }, undefined, true)
  }
}

async function refresh() {
  connectionError.value = ''
  try {
    session.value = await readSession()
    if (!session.value.username) void audio.clear(false)
  } catch (reason) {
    connectionError.value = messageFrom(reason, '无法连接到 VenusStream。')
  }
}

async function leave() {
  maintenance.value = false
  try {
    await audio.clear()
    await logout()
    await refresh()
  } catch (reason) {
    connectionError.value = messageFrom(reason, '无法退出登录。')
  }
}

const previousScrollRestoration = history.scrollRestoration
onMounted(() => {
  history.scrollRestoration = 'manual'
  window.addEventListener('popstate', popLocation)
  window.addEventListener('venus-session-expired', refresh)
  void refresh()
})
onUnmounted(() => {
  history.scrollRestoration = previousScrollRestoration
  window.removeEventListener('popstate', popLocation)
  window.removeEventListener('venus-session-expired', refresh)
  captionLibrary.retain()
})
</script>

<template>
  <a href="#workspace" class="skip-link">跳到主要内容</a>
  <header class="site-header">
    <div class="site-header-inner">
      <a class="wordmark" href="/" @click="navigate($event, folderAddress('root'))">
        <span class="project-mark" aria-hidden="true"></span>VenusStream
      </a>
      <nav v-if="session?.username" class="library-tabs" aria-label="影片库栏目">
        <a v-for="tab in tabs" :key="tab.label" :href="address(viewAddress(tab.view)).href"
          :aria-current="view === tab.view ? (mediaId ? 'location' : 'page') : undefined"
          :data-return-focus="'tab-' + tab.label"
          @click="navigate($event, viewAddress(tab.view))">{{ tab.label }}</a>
      </nav>
      <div v-if="session?.username" class="session-tools">
        <div id="upload-tasks"></div>
        <ActionDisclosure label="账户" class="account-control">
          <template #label><UserRound :size="18" aria-hidden="true" /></template>
          <template #default="{ close }">
            <span class="account-name">{{ session.username }}</span>
            <button v-if="session.local" type="button" class="action-item" @click="close(); maintenance = true">媒体库维护</button>
            <button type="button" class="action-item" @click="close(); leave()">退出登录</button>
          </template>
        </ActionDisclosure>
      </div>
      <span v-else class="site-scope">家庭影片库</span>
    </div>
  </header>
  <main id="workspace" ref="workspace" class="workspace" :class="{ 'workspace-with-audio': showAudioBar }" tabindex="-1">
    <FeedbackState v-if="connectionError" state="error" :title="connectionError">
      <template #actions><button class="button button-soft" type="button" @click="refresh">重试</button></template>
    </FeedbackState>
    <FeedbackState v-else-if="!session" state="loading" title="正在连接影片库" />
    <AuthPanel v-else-if="!session.username" :session="session" @ready="session = $event" />
    <template v-else>
      <LibraryView v-show="!view && !mediaId" :folder="folder" :query="query" :page="page" :visible="!view && !mediaId"
        @folder="showFolder" @search="update({ q: $event, page: null })" @ready="routeReady"
        @page="update({ page: $event })" @correct-page="update({ page: $event }, undefined, true)" @open="openMedia" />
      <PersonalShelf v-if="view" v-show="!mediaId" :key="view" :view="view" :page="page" :visible="!mediaId"
        @open="openMedia" @page="update({ page: $event })" @ready="routeReady"
        @correct-page="update({ page: $event }, undefined, true)" />
      <MediaDetail v-if="mediaId" :key="mediaId" :id="mediaId"
        :handoff="videoHandoff?.id === mediaId ? videoHandoff.preferences : undefined"
        :return-url="address({ media: null }).href" :return-label="tabs.find(tab => tab.view === view)?.label || '目录'"
        @back="back" @ready="routeReady" @folder="showFolder" @neighbor="openVideoNeighbor" @consumed="videoHandoff = null" />
    </template>
  </main>
  <LibraryMaintenance v-if="maintenance && session?.local && session.username" @close="maintenance = false" />
  <audio v-if="session?.username" ref="audio-element" hidden preload="metadata"
    @loadedmetadata="audio.metadata" @durationchange="audio.metadata" @timeupdate="audio.time"
    @playing="audio.onPlaying" @pause="audio.onPause" @seeked="audio.onSeek" @ended="audio.ended" @error="audio.fail"></audio>
  <MiniAudioPlayer v-if="showAudioBar && audioId" :href="address({ media: audioId }).href"
    @open="navigate($event, { media: audioId })" />
  <p v-if="captionNotice" class="sr-only" role="status">{{ captionNotice }}</p>
  <Teleport to="body">
    <Transition name="caption-float" :css="captionMode !== 'desktop'"
      @before-enter="element => setInactiveWindow(element, false)"
      @enter="focusInlineWindow"
      @before-leave="element => setInactiveWindow(element, true)">
      <CaptionWindowView v-if="captionMode === 'inline' && audioId" :source="playingCaptions" :desktop="false"
        @open="openPlayingAudio" @close="captionWindow.dismiss()" />
    </Transition>
  </Teleport>
  <Teleport v-if="captionMode === 'desktop' && audioId && captionTarget" :to="captionTarget">
    <CaptionWindowView :source="playingCaptions" desktop @open="openPlayingAudio" @close="captionWindow.dismiss()" />
  </Teleport>
</template>

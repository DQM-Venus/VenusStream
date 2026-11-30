<script setup lang="ts">
import { computed, onMounted, onUnmounted, shallowRef, watch } from 'vue'
import { Heart, History, PlayCircle } from '@lucide/vue'
import FeedbackState from './FeedbackState.vue'
import ThumbnailPreview from './ThumbnailPreview.vue'
import { getShelf, messageFrom, setFavorite, type Page, type ShelfItem, type ShelfView } from './api'
import { formatDuration } from './format'

const props = defineProps<{ view: ShelfView; page: number; visible: boolean }>()
const emit = defineEmits<{ open: [id: string, focus: string]; page: [page: number]; 'correct-page': [page: number]; ready: [] }>()
const result = shallowRef<Page<ShelfItem> | null>(null)
const error = shallowRef('')
const busy = shallowRef(false)
const removing = shallowRef('')
const ready = computed(() => Boolean(error.value || result.value?.page === props.page))
const headings = { favorites: '收藏', continue: '继续观看', history: '观看历史' }
const empty = { favorites: '收藏的音频和影片会出现在这里。', continue: '播放一段音频或影片后，可以从这里继续。',
  history: '开始播放或手动记录后，这里会显示播放记录。' }
const icons = { favorites: Heart, continue: PlayCircle, history: History }
const formatDate = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium' })
let pending: AbortController | undefined

async function load() {
  pending?.abort()
  const controller = new AbortController()
  pending = controller
  busy.value = true
  error.value = ''
  try {
    const data = await getShelf(props.view, props.page, controller.signal)
    if (!controller.signal.aborted) {
      result.value = data
      const last = Math.max(0, Math.ceil(data.total / data.size) - 1)
      if (props.page > last) emit('correct-page', last)
    }
  } catch (reason) {
    if (!controller.signal.aborted) error.value = messageFrom(reason, '无法读取观看列表。')
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}

function key(item: ShelfItem) {
  return 'shelf-' + item.id
}

function open(event: MouseEvent, item: ShelfItem) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  event.preventDefault()
  emit('open', item.mediaId, key(item))
}

function link(id: string) {
  const params = new URLSearchParams(location.search)
  params.set('media', id)
  return '/?' + params
}

function watchLabel(item: ShelfItem) {
  if (item.watched) return item.kind === 'audio' ? '已听完' : '已看'
  if (item.positionMs) return (item.kind === 'audio' ? '已听到 ' : '已看到 ') + formatDuration(item.positionMs / 1000)
  return '未开始'
}

async function remove(id: string) {
  removing.value = id
  try {
    await setFavorite(id, false)
    await load()
  } catch (reason) {
    error.value = messageFrom(reason, '无法取消收藏。')
  } finally {
    removing.value = ''
  }
}

function refreshVisible() {
  if (props.visible) void load()
}

watch(() => props.page, () => { result.value = null })
watch(() => [props.page, props.visible], refreshVisible, { immediate: true })
watch(() => [props.visible, ready.value, result.value], () => {
  if (props.visible && ready.value) emit('ready')
}, { flush: 'post' })
onMounted(() => window.addEventListener('venus-progress-saved', refreshVisible))
onUnmounted(() => {
  window.removeEventListener('venus-progress-saved', refreshVisible)
  pending?.abort()
})
</script>

<template>
  <section aria-labelledby="shelf-title" :data-route-active="visible ? '' : undefined" :data-route-ready="ready ? '' : undefined">
    <div class="view-heading shelf-heading">
      <h1 id="shelf-title" tabindex="-1">{{ headings[view] }}</h1>
      <span class="count-label" role="status">{{ result ? result.total + ' 项' : '' }}</span>
    </div>
    <div class="catalog" :aria-busy="busy && Boolean(result?.items.length)">
      <FeedbackState v-if="error" state="error" :title="error">
        <template #actions><button type="button" class="button button-soft" @click="load">重试</button></template>
      </FeedbackState>
      <FeedbackState v-else-if="!result" state="loading" :title="'正在读取' + headings[view]" />
      <FeedbackState v-else-if="!result.items.length" state="empty" :title="empty[view]" :icon="icons[view]" />
      <ul v-else class="catalog-entries shelf-list">
        <li v-for="item in result.items" :key="item.id" class="catalog-entry">
          <a v-if="item.available" class="shelf-entry"
            :href="link(item.mediaId)" :data-return-focus="key(item)" @click="open($event, item)">
            <ThumbnailPreview :id="item.mediaId" :enabled="visible" :audio="item.kind === 'audio'" />
            <span class="entry-main">
              <strong>{{ item.title }}</strong>
              <span v-if="view === 'history'" class="shelf-activity">
                {{ item.kind === 'audio' ? '上次收听' : '上次观看' }} <time :datetime="new Date(item.activityAt).toISOString()">{{ formatDate.format(item.activityAt) }}</time>
              </span>
              <span v-if="view === 'continue'" class="shelf-activity">{{ watchLabel(item) }}</span>
              <progress v-if="view === 'continue' && !item.watched && item.durationMs && item.positionMs"
                :value="item.positionMs" :max="item.durationMs" aria-label="播放进度" />
              <span class="entry-meta">
                {{ item.format.toUpperCase() }}{{ view !== 'continue' ? ' · ' + watchLabel(item) : '' }}{{ item.source === 'manual' ? ' · 手动记录' : '' }}
              </span>
            </span>
            <span v-if="view === 'continue'" class="shelf-play"><PlayCircle :size="21" aria-hidden="true" /> <span>继续播放</span></span>
          </a>
          <div v-else class="shelf-entry shelf-unavailable">
            <span class="entry-main"><strong>{{ item.title }}</strong><span class="entry-meta">文件已不在目录</span></span>
          </div>
          <button v-if="view === 'favorites'" type="button" class="icon-button entry-action"
            :aria-label="'取消收藏 ' + item.title" :disabled="Boolean(removing)" @click="remove(item.mediaId)">
            <Heart :size="18" fill="currentColor" aria-hidden="true" />
          </button>
        </li>
      </ul>
      <nav v-if="result && result.total > result.size" class="pagination" aria-label="观看列表分页">
        <button type="button" class="button button-soft" :disabled="busy || !page" @click="emit('page', page - 1)">上一页</button>
        <span>第 {{ page + 1 }} / {{ Math.ceil(result.total / result.size) }} 页</span>
        <button type="button" class="button button-soft" :disabled="busy || (page + 1) * result.size >= result.total"
          @click="emit('page', page + 1)">下一页</button>
      </nav>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, shallowRef, useTemplateRef, watch } from 'vue'
import { ArrowDownWideNarrow, ArrowUpNarrowWide, ChevronDown, ChevronRight, FolderOpen, FolderPlus, Grid2X2, List, RefreshCw, Search, X } from '@lucide/vue'
import ActionDisclosure from './ActionDisclosure.vue'
import FeedbackState from './FeedbackState.vue'
import MediaList from './MediaList.vue'
import StatusMessage from './StatusMessage.vue'
import UploadPanel from './UploadPanel.vue'
import { messageFrom, mkdir, setFavorite, setScope, type Order, type Sort } from './api'
import { useLibrary } from './useLibrary'

const props = defineProps<{ folder: string; query: string; page: number; visible: boolean }>()
const emit = defineEmits<{
  folder: [id: string, focus?: string]
  open: [id: string, focus: string]
  search: [query: string]
  page: [page: number]
  'correct-page': [page: number]
  ready: []
}>()
const persistedSort = localStorage.getItem('venus-sort')
const sort = shallowRef<Sort>(persistedSort === 'modified' || persistedSort === 'size' || persistedSort === 'duration'
  ? persistedSort : 'name')
const order = shallowRef<Order>(localStorage.getItem('venus-order') === 'desc' ? 'desc' : 'asc')
const savedLayout = localStorage.getItem('venus-layout')
const layout = shallowRef(savedLayout === 'grid' || savedLayout === 'list' ? savedLayout
  : matchMedia('(pointer: coarse), (hover: none) and (any-pointer: coarse)').matches ? 'grid' : 'list')
const { data, scan, searching, starting, error, scanError, load, rescan } = useLibrary(props, sort, order)
const draft = shallowRef(props.query)
const create = shallowRef(false)
const folderInput = useTemplateRef<HTMLInputElement>('folder-name')
const name = shallowRef('')
const status = shallowRef('')
const actionError = shallowRef('')
const busy = shallowRef('')
const scanning = computed(() => starting.value || scan.value?.state === 'running')
const crumbs = computed(() => data.value?.breadcrumbs || [])
const folderName = computed(() => crumbs.value.at(-1)?.name || '影片库')
const ready = computed(() => Boolean(error.value || (data.value && data.value.page === props.page)))

const scanLabel = computed(() => {
  if (scanning.value) return '正在扫描视频目录'
  if (scan.value?.state === 'unconfigured') return '等待配置视频目录'
  if (scan.value?.state === 'failed') return scan.value.message || '扫描未完成'
  if (scan.value?.state === 'complete' && scan.value.finishedAt) {
    const time = new Date(scan.value.finishedAt).toLocaleString('zh-CN', {
      month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit',
    })
    return '最近扫描 ' + time + (scan.value.failures ? ' · ' + scan.value.failures + ' 个文件的参数读取失败' : '')
  }
  return '等待扫描'
})

watch(() => props.query, value => { draft.value = value })
watch(() => [props.folder, props.query], () => {
  create.value = false
  name.value = ''
  status.value = ''
  actionError.value = ''
})
watch(data, value => {
  if (!value) return
  const last = Math.max(0, Math.ceil(value.total / value.size) - 1)
  if (value.page > last) emit('correct-page', last)
})
watch(() => [props.visible, ready.value, data.value], () => {
  if (props.visible && ready.value) emit('ready')
}, { flush: 'post' })
watch([sort, order], () => {
  localStorage.setItem('venus-sort', sort.value)
  localStorage.setItem('venus-order', order.value)
  if (props.page) emit('page', 0)
})
watch(layout, value => localStorage.setItem('venus-layout', value))

function submitSearch() {
  const next = draft.value.trim()
  if (next === props.query && props.page === 0) void load()
  else emit('search', next)
}

async function run(id: string, work: () => Promise<void>) {
  busy.value = id
  actionError.value = ''
  status.value = ''
  try {
    await work()
    await load()
    return true
  } catch (reason) {
    actionError.value = messageFrom(reason, '操作未完成。')
    return false
  } finally {
    busy.value = ''
  }
}

function allowWrite() {
  const id = props.folder
  return run('scope', async () => {
    await setScope(id)
    status.value = '已设置可写文件夹。'
  })
}

function newFolder() {
  const id = props.folder
  const value = name.value
  return run('create', async () => {
    await mkdir(id, value)
    create.value = false
    name.value = ''
    status.value = '文件夹已创建。'
  })
}

function showCreate() {
  create.value = true
  void nextTick(() => folderInput.value?.focus())
}

function followFolder(event: MouseEvent, id: string) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  event.preventDefault()
  emit('folder', id, 'breadcrumb-' + id)
}
</script>

<template>
  <section aria-labelledby="library-title" :data-route-active="visible ? '' : undefined"
    :data-route-ready="ready ? '' : undefined">
    <nav v-if="!query && crumbs.length > 1" class="breadcrumbs" aria-label="当前文件夹">
        <template v-for="(crumb, index) in crumbs" :key="crumb.id">
          <ChevronRight v-if="index" :size="14" aria-hidden="true" />
          <span v-if="index === crumbs.length - 1" aria-current="page">{{ crumb.name }}</span>
          <a v-else :href="crumb.id === 'root' ? '/' : '/?folder=' + encodeURIComponent(crumb.id)"
            :data-return-focus="'breadcrumb-' + crumb.id" @click="followFolder($event, crumb.id)">{{ crumb.name }}</a>
        </template>
    </nav>

    <div class="view-heading library-heading">
      <h1 id="library-title" tabindex="-1">{{ query ? '全库搜索' : folderName }}</h1>
        <form class="search-form" role="search" @submit.prevent="submitSearch">
          <label class="search-field">
            <input v-model="draft" type="search" aria-label="搜索全库片名" placeholder="搜索全库片名" data-return-focus="search" />
          </label>
          <button class="icon-button search-submit" type="submit" aria-label="搜索"><Search :size="18" aria-hidden="true" /></button>
          <button v-if="query" class="icon-button search-clear" type="button" aria-label="清空搜索"
            @click="emit('search', '')"><X :size="17" aria-hidden="true" /></button>
        </form>
    </div>

    <div class="catalog-tools">
      <span class="count-label" role="status">
        {{ data ? data.total + ' 项' : '' }}
      </span>
      <div class="catalog-options">
          <label class="select-field"><span>排序</span>
            <select v-model="sort" aria-label="排序字段">
              <option value="name">名称</option>
              <option value="modified">修改时间</option>
              <option value="size">文件大小</option>
              <option value="duration">播放时长</option>
            </select>
          </label>
          <button class="icon-button sort-direction" type="button" :aria-label="'切换' + (order === 'asc' ? '降序' : '升序')"
            :title="order === 'asc' ? '当前升序' : '当前降序'" @click="order = order === 'asc' ? 'desc' : 'asc'">
            <component :is="order === 'asc' ? ArrowUpNarrowWide : ArrowDownWideNarrow" :size="17" aria-hidden="true" />
          </button>
          <div class="view-switch" role="group" aria-label="显示方式">
            <button class="icon-button" type="button" title="列表" aria-label="列表" :aria-pressed="layout === 'list'"
              @click="layout = 'list'"><List :size="18" aria-hidden="true" /></button>
            <button class="icon-button" type="button" title="网格" aria-label="网格" :aria-pressed="layout === 'grid'"
              @click="layout = 'grid'"><Grid2X2 :size="17" aria-hidden="true" /></button>
          </div>
          <ActionDisclosure class="directory-options">
            <template #label>目录操作 <ChevronDown :size="14" aria-hidden="true" /></template>
            <template #default="{ close }">
              <button v-if="!query && data?.writable" class="action-item" type="button" @click="showCreate">
                <FolderPlus :size="17" aria-hidden="true" /> 新建文件夹
              </button>
              <form v-if="create && !query && data?.writable" class="inline-form"
                @submit.prevent="newFolder().then(ok => { if (ok) close(true) })">
                <label>文件夹名称 <input ref="folder-name" v-model="name" required maxlength="240" /></label>
                <div class="button-row">
                  <button class="button button-primary" type="submit" :disabled="Boolean(busy)">创建</button>
                  <button class="button button-soft" type="button" @click="create = false; close(true)">取消</button>
                </div>
              </form>
              <button v-else-if="!query && data?.canSetScope && !data?.writable" class="action-item" type="button"
                :disabled="Boolean(busy)" @click="allowWrite">设为可写文件夹</button>
              <UploadPanel :folder="folder" :name="folderName" :writable="Boolean(!query && data?.writable)"
                @published="load" />
              <div class="action-divider">
                <button class="action-item" type="button" :disabled="scanning || scan?.state === 'unconfigured'" @click="rescan">
                  <RefreshCw :size="16" :class="{ spinning: scanning }" aria-hidden="true" />
                  {{ scanning ? '扫描中' : '重新扫描' }}
                </button>
                <p class="helper action-note">{{ scanLabel }}</p>
              </div>
            </template>
          </ActionDisclosure>
      </div>
    </div>

    <div class="catalog">
      <StatusMessage v-if="scanning" tone="loading">正在扫描视频目录</StatusMessage>
      <StatusMessage v-if="actionError || scanError" tone="error">{{ actionError || scanError }}</StatusMessage>
      <StatusMessage v-if="status" tone="success">{{ status }}</StatusMessage>

      <div :aria-busy="searching && Boolean(data?.items.length)">
        <FeedbackState v-if="error" state="error" :title="error">
          <template #actions>
            <button class="button button-soft" type="button" @click="load">重试</button>
            <button v-if="folder !== 'root' && !query" class="button button-soft" type="button"
              @click="emit('folder', 'root')">返回根目录</button>
          </template>
        </FeedbackState>
        <FeedbackState v-else-if="!data || (searching && !data.items.length)" state="loading"
          :title="query ? '正在搜索' : '正在读取目录'" />
        <FeedbackState v-else-if="!data.items.length && scan?.state === 'unconfigured'" state="empty"
          title="请在 Windows 端配置视频目录" :icon="FolderOpen" />
        <FeedbackState v-else-if="!data.items.length && query" state="empty" :icon="Search"
          title="没有找到匹配的音频或影片" description="试试更短的片名，或返回文件夹继续浏览。">
          <template #actions>
            <button class="button button-soft" type="button" @click="emit('search', '')">返回目录</button>
          </template>
        </FeedbackState>
        <FeedbackState v-else-if="!data.items.length && scanning" state="loading" title="正在索引目录" />
        <FeedbackState v-else-if="!data.items.length" state="empty" title="这个文件夹是空的" :icon="FolderOpen"
          :description="data.writable ? '可以在「目录操作」中上传视频或新建文件夹。' : undefined">
          <template v-if="folder !== 'root'" #actions>
            <button class="button button-soft" type="button"
              @click="emit('folder', crumbs.at(-2)?.id || 'root')">返回上一级</button>
          </template>
        </FeedbackState>
        <MediaList v-else :grid="layout === 'grid'" :items="data.items" :busy="busy" :scan-version="scan?.finishedAt || ''" :visible="visible"
          @folder="(id, focus) => emit('folder', id, focus)" @open="(id, focus) => emit('open', id, focus)"
          @favorite="item => run(item.id, () => setFavorite(item.id, !item.favorite))" />
      </div>
      <nav v-if="data && data.total > data.size" class="pagination" aria-label="目录分页">
        <button class="button button-soft" type="button" :disabled="searching || data.page === 0"
          data-return-focus="previous-page" @click="emit('page', data.page - 1)">上一页</button>
        <span>第 {{ data.page + 1 }} / {{ Math.ceil(data.total / data.size) }} 页</span>
        <button class="button button-soft" type="button"
          :disabled="searching || (data.page + 1) * data.size >= data.total" data-return-focus="next-page"
          @click="emit('page', data.page + 1)">下一页</button>
      </nav>
    </div>
  </section>
</template>

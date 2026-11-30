<script setup lang="ts">
import { ChevronRight, Download, Ellipsis, Folder, Heart } from '@lucide/vue'
import ActionDisclosure from './ActionDisclosure.vue'
import ThumbnailPreview from './ThumbnailPreview.vue'
import type { CatalogEntry } from './api'
import { formatBytes, formatDuration } from './format'

const props = defineProps<{ items: CatalogEntry[]; grid: boolean; busy: string | null; scanVersion: string; visible: boolean }>()
const emit = defineEmits<{ folder: [id: string, focus: string]; open: [id: string, focus: string]; favorite: [item: CatalogEntry] }>()
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short' })

function focusKey(item: CatalogEntry) {
  return item.kind + '-' + item.id
}

function open(event: MouseEvent, item: CatalogEntry) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  event.preventDefault()
  if (item.kind === 'folder') emit('folder', item.id, focusKey(item))
  else emit('open', item.id, focusKey(item))
}

function openLocation(event: MouseEvent, item: CatalogEntry) {
  if (event.button || event.altKey || event.ctrlKey || event.metaKey || event.shiftKey) return
  const folder = item.path.at(-1)
  if (!folder) return
  event.preventDefault()
  emit('folder', folder.id, 'location-' + focusKey(item))
}

function link(item: CatalogEntry) {
  if (item.kind === 'folder') return '/?folder=' + encodeURIComponent(item.id)
  const params = new URLSearchParams(location.search)
  params.set('media', item.id)
  return '/?' + params
}

function description(item: CatalogEntry) {
  if (item.kind === 'folder') return '文件夹'
  const details = [item.format?.toUpperCase()]
  if (!props.grid && item.width && item.height) details.push(item.width + ' × ' + item.height)
  if (item.watched) details.push(item.kind === 'audio' ? '已听完' : '已看')
  else if (item.positionMs) details.push((item.kind === 'audio' ? '已听到 ' : '已看到 ') + formatDuration(item.positionMs / 1000))
  return details.filter(Boolean).join(' · ')
}
</script>

<template>
  <div v-if="!grid" class="catalog-list-head" aria-hidden="true">
    <span>名称</span><span>时长</span><span>大小</span><span>修改日期</span><span></span>
  </div>
  <ul class="catalog-entries" :class="{ 'catalog-grid': grid }">
    <li v-for="item in items" :key="focusKey(item)" class="catalog-entry" :data-kind="item.kind">
      <a class="entry-link" :href="link(item)" :data-return-focus="focusKey(item)" @click="open($event, item)">
        <ThumbnailPreview :id="item.id" :folder="item.kind === 'folder'" :audio="item.kind === 'audio'"
          :version="scanVersion + ':' + item.modifiedAt" :enabled="visible" />
        <span class="entry-main">
          <strong :title="grid ? item.title : undefined">{{ item.title }}</strong>
          <span class="entry-meta">{{ description(item) }}</span>
        </span>
        <span class="entry-numbers" v-if="!grid">
          <span><span class="sr-only">时长 </span>{{ item.durationSeconds == null ? '—' : formatDuration(item.durationSeconds) }}</span>
          <span><span class="sr-only">大小 </span>{{ item.sizeBytes == null ? '—' : formatBytes(item.sizeBytes) }}</span>
          <time v-if="item.modifiedAt > 0" :datetime="new Date(item.modifiedAt).toISOString()">
            <span class="sr-only">修改日期 </span>{{ date.format(item.modifiedAt) }}
          </time>
        </span>
        <span v-if="grid && item.durationSeconds != null" class="thumbnail-duration">{{ formatDuration(item.durationSeconds) }}</span>
      </a>
      <a v-if="item.path.length" class="entry-location"
        :href="'/?folder=' + encodeURIComponent(item.path.at(-1)!.id)"
        :data-return-focus="'location-' + focusKey(item)" @click="openLocation($event, item)">
        <Folder :size="14" aria-hidden="true" />{{ item.path.map(crumb => crumb.name).join(' / ') }}
      </a>
      <div v-if="item.kind !== 'folder'" class="entry-actions">
        <button class="icon-button" type="button"
          :aria-label="'收藏 ' + item.title" :title="item.favorite ? '取消收藏' : '收藏'" :aria-pressed="item.favorite"
          :disabled="Boolean(busy)" @click="emit('favorite', item)">
          <Heart :size="18" :fill="item.favorite ? 'currentColor' : 'none'" aria-hidden="true" />
        </button>
        <ActionDisclosure :label="item.title + ' 的更多操作'">
          <template #label><Ellipsis :size="19" aria-hidden="true" /></template>
          <template #default="{ close }">
            <a class="action-item" :href="'/api/media/' + encodeURIComponent(item.id) + '/download'" download @click="close(true)">
              <Download :size="17" aria-hidden="true" /> 下载原文件
            </a>
          </template>
        </ActionDisclosure>
      </div>
      <ChevronRight v-else class="entry-action folder-arrow" :size="18" aria-hidden="true" />
    </li>
  </ul>
</template>

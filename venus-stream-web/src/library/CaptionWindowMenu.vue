<script setup lang="ts">
import { inject } from 'vue'
import { Captions, PanelTop, PictureInPicture2 } from '@lucide/vue'
import ActionDisclosure from './ActionDisclosure.vue'
import { captionWindowKey } from './useCaptionWindow'

defineProps<{ compact?: boolean; disabled?: boolean }>()
const captions = inject(captionWindowKey)!
const android = /Android/i.test(navigator.userAgent)
</script>

<template>
  <button v-if="android && captions.videoAvailable.value && !disabled" type="button" class="caption-window-button"
    :class="compact ? 'icon-button' : 'button button-soft'" aria-label="字幕画中画" @click="captions.openVideo($event.currentTarget as HTMLElement)">
    <PictureInPicture2 :size="18" aria-hidden="true" /><span v-if="!compact">字幕画中画</span>
  </button>
  <button v-else-if="disabled || (!captions.desktopAvailable && !captions.videoAvailable.value)" type="button" class="caption-window-button"
    :class="compact ? 'icon-button' : 'button button-soft'" :disabled="disabled" aria-label="字幕小窗"
    :title="disabled ? '播放有字幕的音轨后可打开小窗' : '字幕小窗'" @click="captions.openInline($event.currentTarget as HTMLElement)">
    <Captions :size="18" aria-hidden="true" /><span v-if="!compact">字幕小窗</span>
  </button>
  <ActionDisclosure v-else class="caption-window-control" label="字幕小窗">
    <template #label><Captions :size="18" aria-hidden="true" /><span v-if="!compact">字幕小窗</span></template>
    <template #default="{ close }">
      <button class="action-item" type="button" @click="close(true); captions.openInline()">
        <PanelTop :size="17" aria-hidden="true" /> 站内小窗
      </button>
      <button v-if="captions.desktopAvailable" class="action-item" type="button" @click="close(true); captions.openDesktop()">
        <PictureInPicture2 :size="17" aria-hidden="true" /> 桌面置顶
      </button>
      <button v-if="captions.videoAvailable.value" class="action-item" type="button" @click="close(true); captions.openVideo()">
        <PictureInPicture2 :size="17" aria-hidden="true" /> 浏览器画中画
      </button>
    </template>
  </ActionDisclosure>
</template>

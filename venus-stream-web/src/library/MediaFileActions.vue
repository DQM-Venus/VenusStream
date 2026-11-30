<script setup lang="ts">
import { Download, Ellipsis, Heart } from '@lucide/vue'
import ActionDisclosure from './ActionDisclosure.vue'

defineProps<{ id: string; favorite: boolean; busy: boolean; audio?: boolean }>()
const emit = defineEmits<{ favorite: [] }>()
</script>

<template>
  <div class="detail-buttons">
    <button class="button button-soft" type="button" :aria-pressed="favorite" :disabled="busy" @click="emit('favorite')">
      <Heart :size="16" :fill="favorite ? 'currentColor' : 'none'" aria-hidden="true" /> 收藏
    </button>
    <ActionDisclosure :label="audio ? '更多音频操作' : '更多影片操作'">
      <template #label><Ellipsis :size="20" aria-hidden="true" /></template>
      <template #default="{ close }">
        <a :href="'/api/media/' + encodeURIComponent(id) + '/download'" download class="action-item" @click="close(true)">
          <Download :size="17" aria-hidden="true" /> 下载原文件
        </a>
      </template>
    </ActionDisclosure>
  </div>
</template>

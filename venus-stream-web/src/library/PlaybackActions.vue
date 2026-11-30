<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, shallowRef, useTemplateRef, watch } from 'vue'
import { ChevronDown, Copy, ExternalLink, RefreshCw } from '@lucide/vue'
import StatusMessage from './StatusMessage.vue'
import { messageFrom, requestTicket } from './api'

const props = defineProps<{ mediaId: string; prominent: boolean }>()
const emit = defineEmits<{ 'external-play': [] }>()
const ticket = shallowRef<Awaited<ReturnType<typeof requestTicket>> | null>(null)
const note = shallowRef('')
const error = shallowRef('')
const busy = shallowRef(false)
const expanded = shallowRef(false)
const controller = new AbortController()
const details = useTemplateRef<HTMLDetailsElement>('external')
const input = useTemplateRef<HTMLInputElement>('link')
const url = computed(() => ticket.value ? new URL(ticket.value.url, location.origin) : null)
const canCopy = typeof navigator.clipboard?.writeText === 'function'
const android = /Android/i.test(navigator.userAgent)
const players = [
  { label: '打开 MX Player', packageName: 'com.mxtech.videoplayer.ad' },
  { label: '打开 MX Player Pro', packageName: 'com.mxtech.videoplayer.pro' },
]

async function renew() {
  if (busy.value) return
  busy.value = true
  error.value = ''
  note.value = ''
  try {
    ticket.value = await requestTicket(props.mediaId, controller.signal)
  } catch (reason) {
    if (!controller.signal.aborted) error.value = messageFrom(reason, '无法获取外部播放地址。')
  } finally {
    busy.value = false
  }
}

function ensureTicket() {
  if (!ticket.value || ticket.value.expiresAt <= Date.now()) return renew()
}

function toggleOptions() {
  expanded.value = Boolean(details.value?.open)
  if (expanded.value) void ensureTicket()
}

function linkActivated(event: MouseEvent) {
  if (ticket.value && ticket.value.expiresAt > Date.now()) {
    emit('external-play')
    return
  }
  event.preventDefault()
  void ensureTicket()?.then(() => {
    if (ticket.value && !error.value) note.value = '地址已更新，请再次打开播放器。'
  })
}

function intent(packageName: string) {
  const stream = url.value
  if (!stream) return ''
  const fallback = new URL(location.href)
  fallback.hash = 'stream-link'
  return 'intent://' + stream.host + stream.pathname + stream.search
    + '#Intent;scheme=' + stream.protocol.slice(0, -1)
    + ';action=android.intent.action.VIEW;type=video/*;package=' + packageName
    + ';S.browser_fallback_url=' + encodeURIComponent(fallback.href) + ';end'
}

async function copy() {
  if (!url.value) return
  if (ticket.value && ticket.value.expiresAt <= Date.now()) await renew()
  if (!url.value || error.value) return
  try {
    await navigator.clipboard.writeText(url.value.href)
    note.value = '播放地址已复制。'
  } catch {
    note.value = '请选中播放地址并手动复制。'
    input.value?.focus()
  }
}

function revealLink() {
  if (location.hash !== '#stream-link' || !details.value) return
  details.value.open = true
  void ensureTicket()
  void nextTick(() => details.value?.querySelector('summary')?.focus())
}

watch(() => props.prominent, prominent => {
  if (prominent && android) void ensureTicket()
})
onMounted(() => {
  if (props.prominent && android) void ensureTicket()
  revealLink()
  window.addEventListener('hashchange', revealLink)
})
onUnmounted(() => {
  window.removeEventListener('hashchange', revealLink)
  controller.abort()
})
</script>

<template>
  <a v-if="prominent && android && url" class="button button-primary"
    :href="intent('com.mxtech.videoplayer.ad')" @click="linkActivated">
    <ExternalLink :size="17" aria-hidden="true" /> 用 MX Player 播放
  </a>
  <button v-else-if="prominent && android" class="button button-primary" type="button"
    :disabled="busy" @click="renew">{{ busy ? '正在准备 MX Player' : '准备 MX Player' }}</button>
  <details id="stream-link" ref="external" class="external-options" @toggle="toggleOptions">
    <summary class="button" :class="prominent && !android ? 'button-primary' : 'button-soft'">
      {{ prominent && !android ? '外部播放链接' : '外部播放' }} <ChevronDown :size="15" aria-hidden="true" />
    </summary>
    <div class="external-options-body">
      <div class="button-row" role="group" aria-label="安卓播放器" :aria-busy="busy">
        <template v-for="player in players" :key="player.packageName">
          <a v-if="url" class="button button-soft" :href="intent(player.packageName)" @click="linkActivated">{{ player.label }}</a>
          <button v-else type="button" class="button button-soft" disabled>{{ player.label }}</button>
        </template>
      </div>
      <template v-if="url">
        <label class="field-label" for="playback-url">网络串流地址</label>
        <div class="link-field">
          <input id="playback-url" ref="link" :value="url.href" readonly spellcheck="false" @focus="input?.select()" />
          <button v-if="canCopy" class="icon-button" type="button" aria-label="复制播放地址" @click="copy">
            <Copy :size="17" aria-hidden="true" />
          </button>
        </div>
        <p class="helper">在播放器中打开「网络串流」，粘贴此地址。链接有效期为 12 小时。</p>
      </template>
      <StatusMessage v-if="note">{{ note }}</StatusMessage>
      <StatusMessage v-if="error" tone="error">{{ error }}</StatusMessage>
      <button class="button button-soft" type="button" :disabled="busy" @click="renew">
        <RefreshCw :size="16" :class="{ spinning: busy }" aria-hidden="true" />
        {{ busy ? '正在生成地址' : url ? '重新生成地址' : '生成地址' }}
      </button>
    </div>
  </details>
  <StatusMessage v-if="prominent && android && !expanded && error" class="external-feedback" tone="error">{{ error }}</StatusMessage>
  <StatusMessage v-else-if="prominent && android && !expanded && note" class="external-feedback">{{ note }}</StatusMessage>
</template>

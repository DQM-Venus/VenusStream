<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, shallowRef, useTemplateRef } from 'vue'
import { createBackup, findRelinkEntries, listBackups, messageFrom, relinkMedia,
  type LibraryBackup, type RelinkEntry } from './api'
import StatusMessage from './StatusMessage.vue'

const emit = defineEmits<{ close: [] }>()
const dialog = useTemplateRef<HTMLDialogElement>('dialog')
const backups = shallowRef<LibraryBackup[]>([])
const missing = shallowRef<RelinkEntry[]>([])
const targets = shallowRef<RelinkEntry[]>([])
const missingId = shallowRef('')
const targetId = shallowRef('')
const missingQuery = shallowRef('')
const targetQuery = shallowRef('')
const busy = shallowRef(false)
const error = shallowRef('')
const notice = shallowRef('')
const lifetime = new AbortController()
const selected = computed(() => missing.value.find(entry => entry.id === missingId.value))
const targetOptions = computed(() => targets.value.filter(entry => entry.kind === selected.value?.kind))
const validTarget = computed(() => targetOptions.value.find(entry => entry.id === targetId.value))
let searchRequest: AbortController | undefined
const date = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })

async function search() {
  searchRequest?.abort()
  const request = new AbortController()
  searchRequest = request
  try {
    const [absent, found] = await Promise.all([
      findRelinkEntries('missing', missingQuery.value, request.signal),
      findRelinkEntries('targets', targetQuery.value, request.signal),
    ])
    if (request.signal.aborted) return
    missing.value = absent
    targets.value = found
    if (!selected.value) missingId.value = ''
    if (!validTarget.value) targetId.value = ''
  } catch (reason) {
    if (!request.signal.aborted) error.value = messageFrom(reason, '无法读取媒体条目。')
  }
}

async function loadBackups() {
  try {
    backups.value = await listBackups(lifetime.signal)
  } catch (reason) {
    if (!lifetime.signal.aborted) error.value = messageFrom(reason, '无法读取备份。')
  }
}

async function run(task: () => Promise<void>) {
  error.value = ''
  notice.value = ''
  busy.value = true
  try {
    await task()
  } catch (reason) {
    if (!lifetime.signal.aborted) error.value = messageFrom(reason, '操作未完成。')
  } finally {
    busy.value = false
  }
}

function backup() {
  void run(async () => {
    const result = await createBackup()
    if (lifetime.signal.aborted) return
    await loadBackups()
    notice.value = '已创建备份 ' + result.name
  })
}

function relink() {
  const from = selected.value
  const to = validTarget.value
  if (!from || !to || !window.confirm('将「' + from.path + '」关联到「' + to.path + '」并合并播放记录？')) return
  void run(async () => {
    await relinkMedia(from.id, to.id)
    if (lifetime.signal.aborted) return
    missingId.value = ''
    targetId.value = ''
    await search()
    notice.value = '已关联文件，原媒体编号已保留。'
    window.dispatchEvent(new Event('venus-library-changed'))
    window.dispatchEvent(new Event('venus-progress-saved'))
  })
}

onMounted(() => { dialog.value?.showModal(); void loadBackups(); void search() })
onBeforeUnmount(() => { lifetime.abort(); searchRequest?.abort() })
</script>

<template>
  <dialog ref="dialog" class="maintenance-dialog" aria-labelledby="maintenance-title" @close="emit('close')">
    <header>
      <h2 id="maintenance-title">媒体库维护</h2>
      <button type="button" class="button button-soft" @click="dialog?.close()">关闭</button>
    </header>
    <StatusMessage v-if="error" tone="error">{{ error }}</StatusMessage>
    <StatusMessage v-if="notice" tone="success">{{ notice }}</StatusMessage>
    <section>
      <h3>数据库备份</h3>
      <button type="button" class="button button-primary" :disabled="busy" @click="backup">立即备份</button>
      <p v-if="!backups.length" class="helper">暂无可用备份。</p>
      <ul v-else class="backup-list">
        <li v-for="entry in backups" :key="entry.name">
          <time :datetime="entry.createdAt">{{ date.format(new Date(entry.createdAt)) }}</time>
          <code>{{ entry.name }}</code>
        </li>
      </ul>
      <p class="helper">恢复时请先停止服务，再运行「恢复VenusStream.cmd」。</p>
    </section>
    <section>
      <h3>重新关联文件</h3>
      <form class="maintenance-filters" @submit.prevent="search">
        <label>查找缺失条目 <input v-model="missingQuery" type="search" /></label>
        <label>查找目标文件 <input v-model="targetQuery" type="search" /></label>
        <button type="submit" class="button button-soft" :disabled="busy">搜索</button>
      </form>
      <div class="maintenance-filters">
        <label>缺失条目
          <select v-model="missingId" @change="targetId = ''">
            <option value="">选择待恢复的条目</option>
            <option v-for="entry in missing" :key="entry.id" :value="entry.id">{{ entry.path }}</option>
          </select>
        </label>
        <label>目标文件
          <select v-model="targetId" :disabled="!selected">
            <option value="">选择已入库的原文件</option>
            <option v-for="entry in targetOptions" :key="entry.id" :value="entry.id">{{ entry.path }}</option>
          </select>
        </label>
        <button type="button" class="button button-primary" :disabled="busy || !validTarget" @click="relink">关联文件</button>
      </div>
    </section>
  </dialog>
</template>

<style scoped>
.maintenance-dialog {
  width: min(720px, calc(100% - 28px)); max-height: 86dvh; overflow: auto; padding: 20px;
  color: var(--text); background: var(--raised); border: 1px solid var(--rule); border-radius: var(--radius);
}
.maintenance-dialog::backdrop { background: #000a; }
header { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
section { margin-top: 18px; padding-top: 14px; border-top: 1px solid var(--rule); }
h3, p { margin: 0 0 10px; }
.backup-list { padding-inline-start: 20px; }
.backup-list code { margin-inline-start: 8px; overflow-wrap: anywhere; }
.maintenance-filters { display: flex; align-items: end; gap: 8px; margin-block: 8px; flex-wrap: wrap; }
.maintenance-filters label { flex: 1 1 180px; min-width: 0; }
.maintenance-filters input, .maintenance-filters select {
  display: block; width: 100%; min-height: 42px; padding: 6px 8px; margin-top: 4px;
  color: var(--text); background: var(--ground); border: 1px solid var(--rule); border-radius: 5px;
}
</style>

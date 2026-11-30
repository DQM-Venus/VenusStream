<script setup lang="ts">
import { computed, markRaw, onUnmounted, ref, useTemplateRef, watch } from 'vue'
import { Upload } from 'tus-js-client'
import { ArrowUpToLine, Upload as UploadIcon } from '@lucide/vue'
import ActionDisclosure from './ActionDisclosure.vue'
import StatusMessage from './StatusMessage.vue'
import { acceptedMediaFormats, csrfHeader, messageFrom, publishUpload } from './api'

const props = defineProps<{ folder: string; name: string; writable: boolean }>()
const emit = defineEmits<{ published: [] }>()
const fileExtensions = ref<string[]>([])
const acceptedFiles = computed(() => fileExtensions.value.join(','))
const supportedLabels = computed(() => fileExtensions.value.map(extension => extension.slice(1).toUpperCase()).join('、'))
const maxUploadBytes = 64 * 1024 ** 3
type State = 'queued' | 'uploading' | 'pausing' | 'paused' | 'publishing' | 'complete' | 'failed'
interface Job {
  id: number
  file: File
  folder: string
  name: string
  destination: string
  state: State
  percent: number
  error: string
  upload?: Upload
  url?: string
}
const input = useTemplateRef<HTMLInputElement>('files')
const jobs = ref<Job[]>([])
const pending = computed(() => jobs.value.filter(job => job.state !== 'complete').length)
const selectionError = ref('')
const taskMessage = ref('')
let active = false
let disposed = false
let nextId = 1
let formatsRequest: AbortController | undefined

async function loadFormats() {
  formatsRequest?.abort()
  const controller = new AbortController()
  formatsRequest = controller
  selectionError.value = ''
  try {
    fileExtensions.value = (await acceptedMediaFormats(controller.signal)).map(extension => '.' + extension)
  } catch (error) {
    if (!controller.signal.aborted) selectionError.value = messageFrom(error, '无法读取上传格式。')
  }
}

watch(() => props.writable, writable => {
  if (writable && !fileExtensions.value.length) void loadFormats()
}, { immediate: true })

function enqueue(files: FileList | null) {
  if (!props.writable || !files) return
  selectionError.value = ''
  let added = 0
  for (const file of files) {
    const dot = file.name.lastIndexOf('.')
    const extension = dot < 0 ? '' : file.name.slice(dot).toLowerCase()
    if (!fileExtensions.value.includes(extension) || file.size <= 0 || file.size > maxUploadBytes) {
      selectionError.value = '请选择 64 GiB 以内的受支持音频或视频文件。'
      continue
    }
    jobs.value.push({ id: nextId++, file: markRaw(file), folder: props.folder, name: file.name,
      destination: props.name, state: 'queued', percent: 0, error: '' })
    added++
  }
  if (added) taskMessage.value = '已添加 ' + added + ' 个上传任务。'
  void run()
}

function select(event: Event) {
  const element = event.target as HTMLInputElement
  enqueue(element.files)
  element.value = ''
}

function drop(event: DragEvent) {
  enqueue(event.dataTransfer?.files || null)
}

async function finish(job: Job) {
  if (disposed) return
  job.state = 'publishing'
  try {
    if (!job.url) throw new Error('找不到上传记录。')
    await publishUpload(job.url)
    job.state = 'complete'
    job.percent = 100
    taskMessage.value = job.name + ' 已上传。'
    emit('published')
  } catch (reason) {
    job.state = 'failed'
    job.error = messageFrom(reason, '上传完成后无法入库。')
    taskMessage.value = job.name + ' 无法入库，可重试。'
  } finally {
    active = false
    void run()
  }
}

function resume(job: Job) {
  job.state = 'queued'
  job.error = ''
  taskMessage.value = '已安排继续上传 ' + job.name + '。'
  void run()
}

async function pause(job: Job) {
  if (job.state === 'queued') {
    job.state = 'paused'
    taskMessage.value = '已暂停上传 ' + job.name + '。'
    return
  }
  if (job.state === 'uploading') {
    job.state = 'pausing'
    try {
      await job.upload?.abort()
      job.state = 'paused'
      taskMessage.value = '已暂停上传 ' + job.name + '。'
    } catch (reason) {
      job.state = 'failed'
      job.error = messageFrom(reason, '无法暂停上传。')
    } finally {
      active = false
      void run()
    }
  }
}

async function run() {
  if (active || disposed) return
  const job = jobs.value.find(item => item.state === 'queued')
  if (!job) return
  active = true
  if (job.url) {
    await finish(job)
    return
  }
  job.state = 'uploading'
  const upload = markRaw(new Upload(job.file, {
    endpoint: '/api/uploads',
    chunkSize: 8 * 1024 * 1024,
    retryDelays: [0, 1000, 3000, 5000],
    metadata: { filename: job.name, folderId: job.folder },
    fingerprint: async file => ['venusstream-02', location.origin, job.folder, job.name, (file as File).size,
      (file as File).lastModified].join(':'),
    onBeforeRequest: request => request.setHeader('X-CSRF-TOKEN', csrfHeader()),
    onProgress: (sent, total) => {
      if (job.upload === upload && job.state === 'uploading') job.percent = total ? Math.floor(sent / total * 100) : 0
    },
    onSuccess: () => {
      if (job.state !== 'uploading' || job.upload !== upload || disposed) return
      job.url = upload.url || undefined
      void finish(job)
    },
    onError: error => {
      if (job.state !== 'uploading' || job.upload !== upload || disposed) return
      job.state = 'failed'
      const status = 'originalResponse' in error ? error.originalResponse?.getStatus() : undefined
      job.error = status === 409 ? '已有同名文件，请在电脑上改名后重新选择。'
        : status === 507 ? '磁盘剩余空间不足。' : '上传中断。可以点击继续重试。'
      taskMessage.value = job.name + ' 上传中断。'
      active = false
      void run()
    },
  }))
  job.upload = upload
  try {
    const previous = await upload.findPreviousUploads()
    if (disposed || job.state !== 'uploading' || job.upload !== upload) return
    if (previous[0]) upload.resumeFromPreviousUpload(previous[0])
    upload.start()
  } catch (reason) {
    if (job.state !== 'uploading' || job.upload !== upload || disposed) return
    job.state = 'failed'
    job.error = messageFrom(reason, '无法读取续传记录。')
    active = false
    void run()
  }
}

onUnmounted(() => {
  disposed = true
  formatsRequest?.abort()
  for (const job of jobs.value) {
    if (job.state === 'uploading') void job.upload?.abort()
  }
})
</script>

<template>
  <section v-if="writable" class="upload-section" aria-label="上传视频和音频"
    @dragover.prevent @drop.prevent="drop">
    <input ref="files" type="file" :accept="acceptedFiles" multiple hidden @change="select" />
    <button type="button" class="action-item" :disabled="!acceptedFiles" @click="input?.click()">
      <UploadIcon :size="16" aria-hidden="true" /> 上传媒体
    </button>
    <p v-if="acceptedFiles" class="helper action-note">可拖放 {{ supportedLabels }}</p>
    <button v-else-if="selectionError" class="action-item" type="button" @click="loadFormats">重试读取上传格式</button>
    <StatusMessage v-if="selectionError" tone="error">{{ selectionError }}</StatusMessage>
  </section>
  <Teleport to="#upload-tasks">
    <span role="status" class="sr-only">{{ taskMessage }}</span>
    <ActionDisclosure v-if="jobs.length" class="task-control" :label="pending ? '上传任务，' + pending + ' 项待完成' : '上传任务'">
      <template #label><ArrowUpToLine :size="17" aria-hidden="true" /><span v-if="pending" class="task-count">{{ pending }}</span></template>
      <h2>上传任务</h2>
      <ul class="upload-jobs">
        <li v-for="job in jobs" :key="job.id">
          <div class="job-title">{{ job.name }}<span>{{ job.destination }}</span></div>
          <progress v-if="job.state !== 'complete'" :value="job.percent" max="100" :aria-label="'上传进度 ' + job.name" />
          <small v-if="job.error" class="job-error">{{ job.error }}</small>
          <small v-else class="job-state" :data-state="job.state">{{ ({ queued: '排队中', uploading: job.percent + '%', pausing: '正在暂停', paused: '已暂停',
            publishing: '正在校验入库', complete: '上传完成', failed: '等待重试' })[job.state] }}</small>
          <button v-if="job.state === 'queued' || job.state === 'uploading' || job.state === 'pausing'" type="button"
            class="button button-soft" :disabled="job.state === 'pausing'" @click="pause(job)">暂停</button>
          <button v-else-if="job.state === 'paused' || job.state === 'failed'" type="button"
            class="button button-soft" @click="resume(job)">继续</button>
        </li>
      </ul>
    </ActionDisclosure>
  </Teleport>
</template>

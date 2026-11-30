<script setup lang="ts">
import { shallowRef } from 'vue'
import { LogIn, RefreshCw } from '@lucide/vue'
import StatusMessage from './library/StatusMessage.vue'
import { login, messageFrom, readSession, setup, type Session } from './library/api'

const props = defineProps<{ session: Session }>()
const emit = defineEmits<{ ready: [session: Session] }>()
const username = shallowRef('')
const password = shallowRef('')
const error = shallowRef('')
const pending = shallowRef(false)

async function submit() {
  if (pending.value) return
  pending.value = true
  error.value = ''
  try {
    if (!props.session.configured) await setup(username.value, password.value)
    await login(username.value, password.value)
    password.value = ''
    emit('ready', await readSession())
  } catch (reason) {
    error.value = messageFrom(reason, '无法完成登录。')
  } finally {
    pending.value = false
  }
}
</script>

<template>
  <section class="panel auth-panel" aria-labelledby="auth-title">
    <h1 id="auth-title">{{ session.configured ? '登录影片库' : '创建本机账户' }}</h1>
    <p v-if="!session.configured && !session.local" class="helper">请先在运行服务的 Windows 电脑上打开网页并创建账户。</p>
    <form v-else class="auth-form" @submit.prevent="submit">
      <label>用户名 <input v-model.trim="username" maxlength="32" autocomplete="username" required /></label>
      <label>密码 <input v-model="password" type="password"
        :autocomplete="session.configured ? 'current-password' : 'new-password'"
        :minlength="session.configured ? undefined : 10" required /></label>
      <p v-if="!session.configured" class="helper">用同一个账户在电脑和平板同步收藏、观看记录和续播。密码至少 10 个字符。</p>
      <StatusMessage v-if="error" tone="error">{{ error }}</StatusMessage>
      <button class="button button-primary" type="submit" :disabled="pending" :aria-busy="pending">
        <component :is="pending ? RefreshCw : LogIn" :size="17" :class="{ spinning: pending }" aria-hidden="true" />
        {{ session.configured ? '登录' : '创建账户并登录' }}
      </button>
    </form>
  </section>
</template>

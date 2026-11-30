<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { RouterView, useRoute } from 'vue-router'
import AppHeader from './components/AppHeader.vue'
import {
  fetchCurrentUser,
  fetchPlatformInfo,
  type CurrentUser,
  type PlatformInfo,
} from './api/platform'

const fallbackPlatform: PlatformInfo = {
  name: '苍穹星链无人机管理平台',
  shortName: '苍穹·星链',
  slogan: 'UAV OPERATIONS CENTER',
  version: '0.1.0',
}

const fallbackUser: CurrentUser = {
  account: 'admin',
  displayName: '平台管理员',
  role: 'ADMIN',
  avatarText: '管',
}

const platform = ref<PlatformInfo>(fallbackPlatform)
const user = ref<CurrentUser>(fallbackUser)
const route = useRoute()
const immersive = computed(() => route.meta.immersive === true)

function syncDocumentTitle() {
  const pageTitle = route.meta.title as string | undefined
  document.title = pageTitle
    ? `${pageTitle} · ${platform.value.shortName}`
    : platform.value.name
}

onMounted(async () => {
  const [platformResult, userResult] = await Promise.allSettled([
    fetchPlatformInfo(),
    fetchCurrentUser(),
  ])

  if (platformResult.status === 'fulfilled') {
    platform.value = platformResult.value
  }
  if (userResult.status === 'fulfilled') {
    user.value = userResult.value
  }
  syncDocumentTitle()
})

watch(platform, syncDocumentTitle)
watch(() => route.fullPath, syncDocumentTitle)
</script>

<template>
  <div class="app-shell" :class="{ 'app-shell--immersive': immersive }">
    <AppHeader :platform="platform" :user="user" />
    <main class="app-main" :class="{ 'app-main--fullbleed': immersive }">
      <RouterView />
    </main>
    <!--
      AI Copilot 暂时关闭：组件仍保留在 components/AiCopilot.vue，
      调试完成后重新引入并挂载即可恢复。当前不渲染，避免连接 Agent WebSocket
      以及任何 LLM / MCP 真实接口。
    -->
  </div>
</template>

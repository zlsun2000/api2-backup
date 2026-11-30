<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import {
  FH2_FRONT_HOST,
  FH2_SERVER_HOST,
  WAYLINE_API_BASE,
  WAYLINE_CESIUM_BASE,
  WAYLINE_RUNTIME_DEPS,
  WAYLINE_SDK_BASE,
  createAuthHeaders,
  prepareFh2Token,
} from '../config/fh2'
import { fetchWaylines, type WaylinePagination, type WaylineSummary } from '../api/waylines'
import { loadScriptOnce, loadStyleOnce, waitForGlobal } from '../composables/useExternalSdk'
import type {
  WaylineEditorError,
  WaylineEditorInstance,
  WaylineEditorOptions,
} from '../types/fh2'

type LoadStatus = 'loading' | 'ready' | 'error'

const PAGE_SIZE = 50
const SHENZHEN = { longitude: 114.0579, latitude: 22.5431, height: 5000 }
const DEFAULT_CAMERA = { longitude: 113.9, latitude: 22.6, height: 500000 }

const route = useRoute()

const status = ref<LoadStatus>('loading')
const errorMessage = ref('')
const editorReady = ref(false)
const libraryOpen = ref(true)
const listLoading = ref(false)
const listError = ref('')
const waylines = ref<WaylineSummary[]>([])
const pagination = ref<WaylinePagination>({ page: 1, pageSize: PAGE_SIZE, total: 0 })
const page = ref(1)
const keyword = ref('')
const currentWaylineId = ref('')
const currentWaylineName = ref('')
const creating = ref(false)
const toast = ref<{ tone: 'success' | 'error' | 'info'; message: string } | null>(null)

let editor: WaylineEditorInstance | null = null
let initializing: Promise<WaylineEditorInstance> | null = null
let disposed = false
let toastTimer: number | null = null
let beforeUnloadHandler: ((event: BeforeUnloadEvent) => void) | null = null

const filteredWaylines = computed(() => {
  const query = keyword.value.trim().toLowerCase()
  if (!query) {
    return waylines.value
  }
  return waylines.value.filter((item) => {
    const haystack = `${item.name} ${item.id} ${item.typeLabel} ${item.droneType ?? ''}`.toLowerCase()
    return haystack.includes(query)
  })
})

const totalPages = computed(() =>
  Math.max(1, Math.ceil((pagination.value.total || waylines.value.length) / PAGE_SIZE)),
)

function formatTime(value: number): string {
  if (!value) {
    return '--'
  }
  const millis = value < 1_000_000_000_000 ? value * 1000 : value
  return new Intl.DateTimeFormat('zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(new Date(millis))
}

function formatSize(value: number): string {
  if (!value || value <= 0) {
    return '--'
  }
  if (value < 1024) {
    return `${value} B`
  }
  if (value < 1024 * 1024) {
    return `${(value / 1024).toFixed(1)} KB`
  }
  return `${(value / (1024 * 1024)).toFixed(2)} MB`
}

function showToast(tone: 'success' | 'error' | 'info', message: string) {
  toast.value = { tone, message }
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer)
  }
  toastTimer = window.setTimeout(() => {
    toast.value = null
    toastTimer = null
  }, 4200)
}

function setDirty(value: boolean) {
  if (value && !beforeUnloadHandler) {
    beforeUnloadHandler = (event: BeforeUnloadEvent) => {
      event.preventDefault()
      event.returnValue = ''
    }
    window.addEventListener('beforeunload', beforeUnloadHandler)
  } else if (!value && beforeUnloadHandler) {
    window.removeEventListener('beforeunload', beforeUnloadHandler)
    beforeUnloadHandler = null
  }
}

async function loadLibrary() {
  listLoading.value = true
  listError.value = ''
  try {
    const response = await fetchWaylines(page.value, PAGE_SIZE)
    waylines.value = response.items
    pagination.value = response.pagination
    if (response.pagination.page > 0) {
      page.value = response.pagination.page
    }
  } catch (error) {
    listError.value = error instanceof Error ? error.message : String(error)
  } finally {
    listLoading.value = false
  }
}

async function goPage(nextPage: number) {
  if (nextPage < 1 || nextPage > totalPages.value || nextPage === page.value) {
    return
  }
  page.value = nextPage
  await loadLibrary()
}

function handleEditorError(data: unknown) {
  const error = data as WaylineEditorError
  const message = `编辑器错误 ${error?.code ?? ''}：${error?.message ?? '未知错误'}`
  if (status.value !== 'ready') {
    status.value = 'error'
    errorMessage.value = message
  }
  showToast('error', message)
}

function handleWaylineSave(data: unknown) {
  const savedId =
    typeof data === 'string'
      ? data
      : data && typeof data === 'object' && 'waylineId' in data
        ? String((data as { waylineId?: string }).waylineId ?? '')
        : ''
  if (savedId) {
    currentWaylineId.value = savedId
  }
  setDirty(false)
  showToast('success', '航线已保存')
  void loadLibrary()
}

function backToLibrary() {
  libraryOpen.value = true
  setDirty(false)
  void loadLibrary()
}

async function createEditor(): Promise<WaylineEditorInstance> {
  status.value = 'loading'
  errorMessage.value = ''
  try {
    prepareFh2Token()
    window.CESIUM_BASE_URL = WAYLINE_CESIUM_BASE

    await loadStyleOnce(`${WAYLINE_CESIUM_BASE}Widgets/widgets.css`)
    await loadStyleOnce(`${WAYLINE_SDK_BASE}/index.css`)
    await loadScriptOnce(`${WAYLINE_CESIUM_BASE}Cesium.js`)
    await waitForGlobal(() => window.Cesium, 30_000, 'Cesium')
    await loadScriptOnce(`${WAYLINE_SDK_BASE}/index.js`)
    const EditorClass = await waitForGlobal(() => window.WaylineEditor, 30_000, 'WaylineEditor')
    if (disposed) {
      throw new Error('页面已关闭')
    }

    const auth = {
      authKeys: ['X-User-Token', 'user_id'],
      headers: () => createAuthHeaders(),
    }
    const options: WaylineEditorOptions = {
      api: {
        baseUrl: WAYLINE_API_BASE,
        auth,
      },
      ws: {
        url: `${FH2_SERVER_HOST.replace(/^http/, 'ws')}/openapi/v0.9/notification/ws/v1/notifications`,
        auth,
      },
      hostUrl: FH2_FRONT_HOST,
      runtimeDepsBasePath: WAYLINE_RUNTIME_DEPS,
      map: {
        mode: 'internal',
        env: {
          cesiumBaseUrl: WAYLINE_CESIUM_BASE,
          terrainKey: '',
          serverUrl: FH2_SERVER_HOST,
          featureGateway: [],
        },
      },
      oss: { objectKeyPrefix: 'cangqiong_starlink' },
      locale: { language: 'zh' },
    }

    const instance = new EditorClass(options)
    editor = instance
    instance.on('error', handleEditorError)
    instance.on('wayline-save', handleWaylineSave)
    instance.on('wayline-creation-saved', handleWaylineSave)
    instance.on('wayline-back', backToLibrary)
    instance.on('collision-back', backToLibrary)
    instance.on('wayline-cancel', backToLibrary)
    instance.on('wayline-creation-cancel', backToLibrary)
    instance.on('jump-to-wayline-list', backToLibrary)
    instance.on('set-router-destroy-confirm-tips', (value) => setDirty(Boolean(value)))

    await instance.loadMap(document.getElementById('map-app-global') ?? undefined, SHENZHEN)
    if (disposed) {
      instance.destroy()
      editor = null
      throw new Error('页面已关闭')
    }
    const mountTarget = document.getElementById('uranus-wayline-app')
    if (!mountTarget) {
      throw new Error('未找到航线编辑器挂载容器 #uranus-wayline-app')
    }
    instance.mount(mountTarget)
    editorReady.value = true
    status.value = 'ready'
    return instance
  } catch (error) {
    if (editor) {
      try {
        editor.destroy()
      } catch {
        // 初始化失败时尽力释放
      }
      editor = null
    }
    editorReady.value = false
    if (!disposed) {
      status.value = 'error'
      errorMessage.value = error instanceof Error ? error.message : String(error)
    }
    throw error
  }
}

function ensureEditor(): Promise<WaylineEditorInstance> {
  if (editor) {
    return Promise.resolve(editor)
  }
  if (!initializing) {
    initializing = createEditor().finally(() => {
      initializing = null
    })
  }
  return initializing
}

async function retryEditor() {
  if (editor) {
    try {
      editor.destroy()
    } catch {
      // 重试前忽略旧实例销毁异常
    }
    editor = null
  }
  try {
    await ensureEditor()
  } catch {
    // 错误已写入页面状态
  }
}

async function createWayline() {
  if (creating.value) {
    return
  }
  creating.value = true
  libraryOpen.value = false
  setDirty(false)
  try {
    const instance = await ensureEditor()
    const result = await instance.create({ centerPoint: SHENZHEN })
    currentWaylineId.value = result.waylineId
    currentWaylineName.value = '新建航线'
    showToast('success', `航线创建成功：${result.waylineId}`)
    await loadLibrary()
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error)
    if (message === 'User cancelled' || message.includes('取消')) {
      showToast('info', '已取消创建航线')
      libraryOpen.value = true
      return
    }
    showToast('error', `创建航线失败：${message}`)
    if (status.value === 'error') {
      errorMessage.value = message
    }
    libraryOpen.value = true
  } finally {
    creating.value = false
  }
}

async function editWayline(item: WaylineSummary) {
  currentWaylineId.value = item.id
  currentWaylineName.value = item.name
  libraryOpen.value = false
  try {
    const instance = await ensureEditor()
    instance.render('edit', {
      waylineId: item.id,
      defaultPosition: DEFAULT_CAMERA,
      from: 'cangqiong-wayline-library',
    })
    status.value = 'ready'
    showToast('info', `正在编辑：${item.name}`)
  } catch (error) {
    showToast('error', `打开航线失败：${error instanceof Error ? error.message : String(error)}`)
    libraryOpen.value = true
  }
}

async function editFromQuery() {
  const queryId = route.query.wayline_id
  if (typeof queryId !== 'string' || !queryId.trim()) {
    return
  }
  currentWaylineId.value = queryId
  currentWaylineName.value = '航线 ' + queryId.slice(0, 8)
  libraryOpen.value = false
  try {
    const instance = await ensureEditor()
    instance.render('edit', {
      waylineId: queryId,
      defaultPosition: DEFAULT_CAMERA,
      from: 'cangqiong-wayline-deeplink',
    })
  } catch {
    // 错误已写入页面状态
  }
}

function destroyEditor() {
  if (editor) {
    try {
      editor.destroy()
    } catch {
      // 卸载阶段忽略 SDK 异常
    }
    editor = null
  }
  editorReady.value = false
}

onMounted(() => {
  document.body.classList.add('set-change-color')
  void loadLibrary()
  const queryId = route.query.wayline_id
  if (typeof queryId === 'string' && queryId.trim()) {
    void editFromQuery()
  } else {
    void ensureEditor().catch(() => {
      // 初始化错误已展示，可点击重试
    })
  }
})

onUnmounted(() => {
  disposed = true
  setDirty(false)
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer)
    toastTimer = null
  }
  destroyEditor()
  document.body.classList.remove('set-change-color')
})
</script>

<template>
  <div class="wayline-page workspace-page">
    <header class="workspace-head">
      <div class="workspace-head__main">
        <p class="module-page__eyebrow">WAYLINE / MISSION PLANNING</p>
        <h1 class="module-page__title">航线管理</h1>
        <p class="workspace-head__sub">
          使用 FlightHub 航线编辑器规划航点、设置飞行参数，并保存到航线库。
        </p>
      </div>
      <div class="workspace-head__actions">
        <span v-if="editorReady && currentWaylineId" class="workspace-chip">
          <span>正在编辑</span>
          <strong>{{ currentWaylineName || currentWaylineId }}</strong>
        </span>
        <span v-else class="workspace-chip workspace-chip--muted">
          <span>{{ status === 'ready' ? '编辑器就绪' : status === 'loading' ? '编辑器加载中' : '编辑器未就绪' }}</span>
        </span>
        <button
          type="button"
          class="workspace-button workspace-button--primary"
          @click="libraryOpen = true"
        >
          航线库
        </button>
      </div>
    </header>

    <div class="workspace-stage wayline-stage">
      <div class="fh2-container wayline-fh2-container">
        <div id="wayline-header"></div>
        <div class="project-details">
          <div id="project-middle-container"></div>
          <div id="project-right-micro-app" class="right-micro-app">
            <div class="maps-micro-app">
              <div id="project-map-app-placeholder" class="map-app-placeholder">
                <div id="map-app-global" class="map-app-container"></div>
              </div>
            </div>
            <div id="wayline-app-container">
              <div id="uranus-wayline-app"></div>
            </div>
          </div>
        </div>
      </div>

      <div v-if="!libraryOpen && status !== 'ready'" class="wayline-cover">
        <div v-if="status === 'loading'" class="wayline-cover__inner">
          <div class="wayline-cover__spinner" aria-hidden="true"></div>
          <strong>正在加载航线编辑器</strong>
          <p>依次加载 Cesium、WaylineEditor SDK 与地图容器…</p>
          <p class="wayline-cover__hint">首次加载资源约 20MB，请稍候</p>
        </div>
        <div v-else class="wayline-cover__inner">
          <div class="wayline-cover__icon">!</div>
          <strong>航线编辑器加载失败</strong>
          <p>{{ errorMessage }}</p>
          <button type="button" class="wayline-primary" @click="retryEditor">重新加载</button>
        </div>
      </div>
    </div>

    <Teleport to="body">
      <Transition name="wayline-drawer">
        <div v-if="libraryOpen" class="wayline-library-overlay" @click.self="libraryOpen = false">
          <aside class="wayline-library" aria-label="航线库">
            <header class="wayline-library__head">
              <div>
                <span class="wayline-library__eyebrow">WAYLINE LIBRARY</span>
                <h1>航线库</h1>
                <p>列出 FlightHub 航线，支持新建与修改</p>
              </div>
              <button type="button" class="wayline-ghost" @click="libraryOpen = false">
                关闭
              </button>
            </header>

            <div class="wayline-library__actions">
              <button type="button" class="wayline-primary" :disabled="creating" @click="createWayline">
                {{ creating ? '创建中…' : '＋ 新建航线' }}
              </button>
              <button type="button" class="wayline-ghost" :disabled="listLoading" @click="loadLibrary">
                刷新
              </button>
            </div>

            <input
              v-model="keyword"
              class="wayline-search"
              type="search"
              placeholder="按名称、ID、类型或机型筛选"
            />

            <div class="wayline-library__meta">
              <span>共 {{ pagination.total || waylines.length }} 条</span>
              <span>第 {{ page }} / {{ totalPages }} 页</span>
              <span v-if="listLoading" class="wayline-library__loading">同步中…</span>
            </div>

            <p v-if="listError" class="wayline-library__error">{{ listError }}</p>

            <div class="wayline-library__list">
              <button
                v-for="item in filteredWaylines"
                :key="item.id"
                type="button"
                class="wayline-card"
                @click="editWayline(item)"
              >
                <span class="wayline-card__top">
                  <strong>{{ item.name || '未命名航线' }}</strong>
                  <em v-if="item.aiWayline">AI</em>
                </span>
                <span class="wayline-card__type">{{ item.typeLabel }}</span>
                <span class="wayline-card__row">
                  <span>{{ item.droneType || '机型未标记' }}</span>
                  <span>{{ formatSize(item.size) }}</span>
                </span>
                <span class="wayline-card__row">
                  <span>更新 {{ formatTime(item.updatedAt) }}</span>
                  <span class="wayline-card__edit">修改 →</span>
                </span>
              </button>

              <div v-if="!filteredWaylines.length && !listLoading" class="wayline-library__empty">
                <strong>{{ keyword ? '没有匹配的航线' : '航线库为空' }}</strong>
                <p>点击“新建航线”在编辑器中规划并保存第一条航线。</p>
              </div>
            </div>

            <footer v-if="totalPages > 1" class="wayline-pagination">
              <button type="button" :disabled="page <= 1" @click="goPage(page - 1)">上一页</button>
              <span>{{ page }} / {{ totalPages }}</span>
              <button type="button" :disabled="page >= totalPages" @click="goPage(page + 1)">
                下一页
              </button>
            </footer>

            <p class="wayline-library__note">
              航线列表由后端 FlightHub SDK 查询；新建与修改通过 WaylineEditor SDK 直接保存到底座。
            </p>
          </aside>
        </div>
      </Transition>

      <Transition name="wayline-toast">
        <div v-if="toast" class="wayline-toast" :class="`wayline-toast--${toast.tone}`">
          {{ toast.message }}
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

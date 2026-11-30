<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import {
  DEFAULT_DRONE_SN,
  DEFAULT_GATEWAY_SN,
  FH2_FRONT_HOST,
  FLY_DATA_SDK_BASE,
  WAYLINE_API_BASE,
  WAYLINE_CESIUM_BASE,
  WAYLINE_RUNTIME_DEPS,
  createFh2Auth,
  prepareFh2Token,
} from '../config/fh2'
import {
  createTask,
  fetchTaskDetail,
  fetchTaskEvents,
  fetchTaskLive,
  fetchTasks,
  pauseTask,
  resumeTask,
  type TaskEventView,
  type TaskLiveResponse,
  type TaskPagination,
  type TaskTrackPoint,
  type TaskView,
} from '../api/tasks'
import { fetchWaylines, type WaylineSummary } from '../api/waylines'
import TaskProgressMap from '../components/TaskProgressMap.vue'
import { loadScriptOnce, loadStyleOnce, waitForGlobal } from '../composables/useExternalSdk'
import type { FlyDataReplayInstance } from '../types/fh2'

type FilterKey = 'all' | 'pending' | 'running' | 'paused' | 'done'
type BusyAction = 'pause' | 'resume'
type ReplayStatus = 'idle' | 'loading' | 'ready' | 'error'

const PAGE_SIZE = 10

const STATUS_TABS: Array<{ key: FilterKey; label: string; statuses: number[] }> = [
  { key: 'all', label: '全部任务', statuses: [] },
  { key: 'pending', label: '待开始', statuses: [0, 9, 10] },
  { key: 'running', label: '执行中', statuses: [2] },
  { key: 'paused', label: '已暂停', statuses: [3] },
  { key: 'done', label: '已结束', statuses: [4, 5, 7, 8] },
]

const UNIT_LABELS: Record<string, string> = {
  unknow: '未知',
  create: '创建任务',
  pause: '暂停任务',
  resume: '恢复任务',
  finish: '任务结束',
  update: '状态更新',
  status: '状态变更',
}

const tasks = ref<TaskView[]>([])
const pagination = ref<TaskPagination>({ page: 1, pageSize: PAGE_SIZE, total: 0 })
const page = ref(1)
const activeFilter = ref<FilterKey>('all')
const listLoading = ref(false)
const listRefreshing = ref(false)
const listError = ref('')

const selectedTask = ref<TaskView | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const taskEvents = ref<TaskEventView[]>([])

const selectedLive = ref<TaskLiveResponse | null>(null)
const liveLoading = ref(false)
const liveError = ref('')
const liveTrail = ref<TaskTrackPoint[]>([])
let trailTaskId = ''
let liveRequestSeq = 0

const busyTaskId = ref('')
const busyAction = ref<BusyAction | null>(null)
const actionLocks = new Set<string>()

const createOpen = ref(false)
const waylines = ref<WaylineSummary[]>([])
const waylineLoading = ref(false)
const waylineError = ref('')
const createForm = ref({
  name: '',
  waylineId: '',
  rthAltitude: 100,
  minBatteryCapacity: 20,
})
const creating = ref(false)
const createError = ref('')

const toast = ref<{ tone: 'success' | 'error' | 'info'; message: string } | null>(null)

const replayOpen = ref(false)
const replayTask = ref<TaskView | null>(null)
const replayStatus = ref<ReplayStatus>('idle')
const replayError = ref('')

let replayInstance: FlyDataReplayInstance | null = null
let toastTimer: number | null = null
let refreshTimer: number | null = null
let liveTimer: number | null = null
let disposed = false

const currentTab = computed(
  () => STATUS_TABS.find((tab) => tab.key === activeFilter.value) ?? STATUS_TABS[0],
)
const totalPages = computed(() =>
  Math.max(1, Math.ceil((pagination.value.total || tasks.value.length) / PAGE_SIZE)),
)
const runningCount = computed(() => tasks.value.filter((task) => task.status === 2).length)
const pausedCount = computed(() => tasks.value.filter((task) => task.status === 3).length)
const recordCount = computed(() => tasks.value.filter((task) => task.recordAvailable).length)
const selectedEvents = computed(() => [...taskEvents.value].reverse())
const liveMessage = computed(() => {
  if (selectedLive.value) {
    return selectedLive.value.message
  }
  return '规划航线、已飞轨迹与飞机实时位置会随任务执行自动刷新'
})
const selectedUpdatedAt = computed(
  () =>
    selectedTask.value?.liveUpdatedAt ||
    selectedLive.value?.live.updatedAt ||
    selectedTask.value?.updatedAt,
)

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

function statusClass(status: number): string {
  if (status === 2) return 'is-running'
  if (status === 3) return 'is-paused'
  if (status === 5) return 'is-success'
  if (status === 4 || status === 7 || status === 8) return 'is-failed'
  if (status === 6) return 'is-hold'
  return 'is-pending'
}

function formatDateTime(value?: string | null): string {
  if (!value) {
    return '--'
  }
  const time = new Date(value)
  if (Number.isNaN(time.getTime())) {
    return value
  }
  return new Intl.DateTimeFormat('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
    hour12: false,
  }).format(time)
}

function formatDuration(seconds?: number | null): string {
  if (!seconds || seconds <= 0) {
    return '--'
  }
  const total = Math.round(seconds)
  const minutes = Math.floor(total / 60)
  const rest = total % 60
  return minutes > 0 ? `${minutes} 分 ${rest} 秒` : `${rest} 秒`
}

function progressPercent(task: TaskView): number {
  if (task.status === 5) {
    return 100
  }
  return Math.max(0, Math.min(100, Math.round((task.progress || 0) * 100)))
}

function progressBadge(source?: string | null): string {
  if (!source) {
    return ''
  }
  if (source.startsWith('inflight')) {
    return '实时'
  }
  if (source === 'estimate-overrun') {
    return '估算·超时'
  }
  return source === 'estimate' ? '估算' : ''
}

function isEstimateSource(source?: string | null): boolean {
  return source === 'estimate' || source === 'estimate-overrun'
}

function actionLabel(action: string): string {
  return UNIT_LABELS[action] ?? action
}

function isBusy(task: TaskView): boolean {
  return busyTaskId.value === task.uuid
}

async function loadTasks(silent = false) {
  if (!silent) {
    listLoading.value = true
    listError.value = ''
  } else if (listRefreshing.value) {
    return
  }
  listRefreshing.value = true
  try {
    const response = await fetchTasks(page.value, PAGE_SIZE, currentTab.value.statuses)
    tasks.value = response.items
    pagination.value = response.pagination
    if (response.pagination.page > 0) {
      page.value = response.pagination.page
    }
    if (selectedTask.value) {
      const fresh = response.items.find((item) => item.uuid === selectedTask.value?.uuid)
      if (fresh) {
        selectedTask.value = { ...selectedTask.value, ...fresh }
      }
    }
  } catch (error) {
    if (!silent) {
      listError.value = error instanceof Error ? error.message : String(error)
    }
  } finally {
    listLoading.value = false
    listRefreshing.value = false
  }
}

function mergeTask(task: TaskView) {
  const index = tasks.value.findIndex((item) => item.uuid === task.uuid)
  if (index >= 0) {
    tasks.value[index] = task
  }
  if (selectedTask.value?.uuid === task.uuid) {
    selectedTask.value = task
  }
}

async function loadDetail(taskId: string, silent = false) {
  if (!silent) {
    detailLoading.value = true
    detailError.value = ''
  }
  try {
    const response = await fetchTaskDetail(taskId)
    if (selectedTask.value?.uuid === taskId) {
      selectedTask.value = response.task
      mergeTask(response.task)
    }
  } catch (error) {
    if (!silent && selectedTask.value?.uuid === taskId) {
      detailError.value = error instanceof Error ? error.message : String(error)
    }
  } finally {
    detailLoading.value = false
  }
}

async function loadEvents(taskId: string, silent = false) {
  try {
    const response = await fetchTaskEvents(taskId)
    if (selectedTask.value?.uuid === taskId) {
      taskEvents.value = response.events
    }
  } catch {
    if (!silent) {
      taskEvents.value = []
    }
  }
}

function distanceMeters(
  a: { latitude: number; longitude: number },
  b: { latitude: number; longitude: number },
): number {
  const radius = 6_371_000
  const toRad = (value: number) => (value * Math.PI) / 180
  const dLat = toRad(b.latitude - a.latitude)
  const dLon = toRad(b.longitude - a.longitude)
  const lat1 = toRad(a.latitude)
  const lat2 = toRad(b.latitude)
  const h =
    Math.sin(dLat / 2) ** 2 + Math.cos(lat1) * Math.cos(lat2) * Math.sin(dLon / 2) ** 2
  return 2 * radius * Math.asin(Math.sqrt(h))
}

/**
 * 底座不提供飞行轨迹时，用实时 OSD 位置在前端累积一条航迹，至少能在地图上
 * 看到飞机实际移动的路径。
 */
function appendTrail(response: TaskLiveResponse) {
  if (response.task.uuid !== trailTaskId) {
    trailTaskId = response.task.uuid
    liveTrail.value = []
  }
  const point = response.position
  if (!point?.available) {
    return
  }
  const last = liveTrail.value[liveTrail.value.length - 1]
  const next: TaskTrackPoint = {
    timestamp: Date.now(),
    latitude: point.latitude,
    longitude: point.longitude,
    height: point.height ?? 0,
  }
  if (last && distanceMeters(last, next) < 1.5) {
    return
  }
  liveTrail.value = [...liveTrail.value, next].slice(-600)
}

async function loadLive(taskId: string, silent = false) {
  const seq = ++liveRequestSeq
  if (!silent) {
    liveLoading.value = true
    liveError.value = ''
  }
  try {
    const response = await fetchTaskLive(taskId)
    if (disposed || seq !== liveRequestSeq || selectedTask.value?.uuid !== taskId) {
      return
    }
    selectedLive.value = response
    liveError.value = ''
    appendTrail(response)
    mergeTask(response.task)
  } catch (error) {
    if (!silent && selectedTask.value?.uuid === taskId) {
      liveError.value = error instanceof Error ? error.message : String(error)
    }
  } finally {
    if (!silent) {
      liveLoading.value = false
    }
  }
}

function selectTask(task: TaskView) {
  selectedTask.value = task
  selectedLive.value = null
  liveTrail.value = []
  trailTaskId = ''
  liveRequestSeq += 1
  taskEvents.value = []
  detailError.value = ''
  liveError.value = ''
  void loadDetail(task.uuid)
  void loadEvents(task.uuid)
  void loadLive(task.uuid)
}

function setFilter(key: FilterKey) {
  if (activeFilter.value === key) {
    return
  }
  activeFilter.value = key
  page.value = 1
  selectedTask.value = null
  selectedLive.value = null
  liveTrail.value = []
  trailTaskId = ''
  liveRequestSeq += 1
  taskEvents.value = []
  void loadTasks()
}

async function goPage(nextPage: number) {
  if (nextPage < 1 || nextPage > totalPages.value || nextPage === page.value) {
    return
  }
  page.value = nextPage
  await loadTasks()
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => window.setTimeout(resolve, ms))
}

async function waitForStatus(taskId: string, expected: number): Promise<boolean> {
  const deadline = Date.now() + 25_000
  while (!disposed && Date.now() < deadline) {
    await delay(1400)
    try {
      const response = await fetchTaskDetail(taskId)
      mergeTask(response.task)
      if (response.task.status === expected) {
        return true
      }
      if ([4, 5, 7, 8].includes(response.task.status)) {
        return false
      }
    } catch {
      // 指令刚下发时详情可能短暂失败，继续轮询
    }
  }
  return false
}

async function changeStatus(task: TaskView, action: BusyAction) {
  if (actionLocks.has(task.uuid) || busyTaskId.value) {
    return
  }
  const expected = action === 'pause' ? 3 : 2
  actionLocks.add(task.uuid)
  busyTaskId.value = task.uuid
  busyAction.value = action
  try {
    const response =
      action === 'pause' ? await pauseTask(task.uuid) : await resumeTask(task.uuid)
    if (response.task) {
      mergeTask(response.task)
    }
    showToast('success', response.message || (action === 'pause' ? '暂停指令已下发' : '恢复指令已下发'))
    const reached = await waitForStatus(task.uuid, expected)
    if (!reached) {
      showToast('info', '指令已下发，任务状态刷新可能稍有延迟，请稍后查看')
    }
    await loadTasks(true)
    await loadEvents(task.uuid, true)
  } catch (error) {
    showToast('error', error instanceof Error ? error.message : String(error))
  } finally {
    actionLocks.delete(task.uuid)
    busyTaskId.value = ''
    busyAction.value = null
  }
}

async function openCreate() {
  createOpen.value = true
  createError.value = ''
  if (waylines.value.length > 0) {
    return
  }
  waylineLoading.value = true
  waylineError.value = ''
  try {
    const response = await fetchWaylines(1, 50)
    waylines.value = response.items
    if (!createForm.value.waylineId && response.items.length > 0) {
      createForm.value.waylineId = response.items[0].id
    }
  } catch (error) {
    waylineError.value = error instanceof Error ? error.message : String(error)
  } finally {
    waylineLoading.value = false
  }
}

function closeCreate() {
  if (creating.value) {
    return
  }
  createOpen.value = false
}

async function submitCreate() {
  if (creating.value) {
    return
  }
  if (!createForm.value.waylineId) {
    createError.value = '请选择要执行的航线'
    return
  }
  creating.value = true
  createError.value = ''
  try {
    const response = await createTask({
      name: createForm.value.name.trim() || undefined,
      waylineId: createForm.value.waylineId,
      dockSn: DEFAULT_GATEWAY_SN,
      droneSn: DEFAULT_DRONE_SN,
      taskType: 1,
      rthAltitude: Number(createForm.value.rthAltitude) || 100,
      minBatteryCapacity: Number(createForm.value.minBatteryCapacity) || 20,
    })
    createOpen.value = false
    showToast('success', response.message || '立即任务已创建')
    createForm.value.name = ''
    activeFilter.value = 'all'
    page.value = 1
    await loadTasks()
    if (response.task) {
      selectTask(response.task)
    }
  } catch (error) {
    createError.value = error instanceof Error ? error.message : String(error)
  } finally {
    creating.value = false
  }
}

async function openReplay(task: TaskView) {
  if (!task.recordAvailable || replayStatus.value === 'loading') {
    return
  }
  destroyReplay()
  replayTask.value = task
  replayOpen.value = true
  replayStatus.value = 'loading'
  replayError.value = ''
  await nextTick()

  try {
    prepareFh2Token()
    window.CESIUM_BASE_URL = WAYLINE_CESIUM_BASE
    await loadStyleOnce(`${WAYLINE_CESIUM_BASE}Widgets/widgets.css`)
    await loadStyleOnce(`${FLY_DATA_SDK_BASE}/index.css`)
    await loadScriptOnce(`${WAYLINE_CESIUM_BASE}Cesium.js`)
    await waitForGlobal(() => window.Cesium, 30_000, 'Cesium')
    await loadScriptOnce(`${FLY_DATA_SDK_BASE}/index.js`)
    const ReplayClass = await waitForGlobal(() => window.FlyDataReplay, 30_000, 'FlyDataReplay')
    if (disposed || !replayOpen.value) {
      return
    }

    const instance = new ReplayClass({
      taskId: task.uuid,
      hostUrl: FH2_FRONT_HOST,
      api: {
        baseUrl: WAYLINE_API_BASE,
        auth: createFh2Auth(),
      },
      runtimeDepsBasePath: WAYLINE_RUNTIME_DEPS,
      map: {
        mode: 'internal',
        container: '#map-app-global',
        env: {
          cesiumBaseUrl: WAYLINE_CESIUM_BASE,
          terrainKey: '',
          featureGateway: [],
        },
      },
      locale: { language: 'zh' },
    })
    replayInstance = instance
    instance.on('error', (data) => {
      const record = data as { code?: number; message?: string }
      replayStatus.value = 'error'
      replayError.value = `回放组件错误 ${record?.code ?? ''}：${record?.message ?? '未知错误'}`
    })

    await instance.loadMap('#map-app-global')
    if (disposed || !replayOpen.value) {
      try {
        instance.destroy()
      } catch {
        // 关闭过程中可能已由 closeReplay 销毁
      }
      replayInstance = null
      return
    }
    const container = document.getElementById('fly-data-app-container')
    if (!container) {
      throw new Error('回放容器 #fly-data-app-container 不存在')
    }
    instance.mount(container)
    replayStatus.value = 'ready'
  } catch (error) {
    replayStatus.value = 'error'
    replayError.value = error instanceof Error ? error.message : String(error)
  }
}

function destroyReplay() {
  if (replayInstance) {
    try {
      replayInstance.destroy()
    } catch {
      // 卸载阶段忽略 SDK 异常
    }
    replayInstance = null
  }
}

function closeReplay() {
  destroyReplay()
  replayOpen.value = false
  replayTask.value = null
  replayStatus.value = 'idle'
  replayError.value = ''
}

onMounted(() => {
  void loadTasks()
  refreshTimer = window.setInterval(() => {
    if (disposed || document.hidden) {
      return
    }
    if (!busyTaskId.value) {
      void loadTasks(true)
    }
    if (selectedTask.value) {
      const taskId = selectedTask.value.uuid
      void loadDetail(taskId, true)
      void loadEvents(taskId, true)
      if (selectedTask.value.status !== 2) {
        void loadLive(taskId, true)
      }
    }
  }, 4000)

  // 执行中的任务以 2 秒间隔刷新进度、位置与轨迹。
  liveTimer = window.setInterval(() => {
    if (disposed || document.hidden || busyTaskId.value) {
      return
    }
    if (selectedTask.value?.status === 2) {
      void loadLive(selectedTask.value.uuid, true)
    }
  }, 2000)
})

onUnmounted(() => {
  disposed = true
  if (refreshTimer !== null) {
    window.clearInterval(refreshTimer)
    refreshTimer = null
  }
  if (liveTimer !== null) {
    window.clearInterval(liveTimer)
    liveTimer = null
  }
  if (toastTimer !== null) {
    window.clearTimeout(toastTimer)
    toastTimer = null
  }
  destroyReplay()
})
</script>

<template>
  <div class="tasks-page">
    <header class="tasks-head">
      <div>
        <span class="module-page__eyebrow">MISSION / CONTROL</span>
        <h1 class="tasks-head__title">航线任务</h1>
        <p class="tasks-head__sub">
          立即任务创建后由 FlightHub 底座自动下发；状态按 待开始 → 执行中 → 已暂停 → 执行中 流转，
          结束后可打开飞行记录回放。
        </p>
      </div>
      <div class="tasks-head__actions">
        <button
          type="button"
          class="tasks-ghost-button"
          :disabled="listLoading || listRefreshing"
          @click="loadTasks()"
        >
          刷新列表
        </button>
        <button type="button" class="tasks-primary-button" @click="openCreate">
          新建任务
        </button>
      </div>
    </header>

    <section class="tasks-stats">
      <article class="tasks-stat">
        <span>任务总数</span>
        <strong>{{ pagination.total }}</strong>
        <em>当前筛选：{{ currentTab.label }}</em>
      </article>
      <article class="tasks-stat tasks-stat--running">
        <span>本页执行中</span>
        <strong>{{ runningCount }}</strong>
        <em>状态 2 · 可暂停</em>
      </article>
      <article class="tasks-stat tasks-stat--paused">
        <span>本页已暂停</span>
        <strong>{{ pausedCount }}</strong>
        <em>状态 3 · 可恢复</em>
      </article>
      <article class="tasks-stat tasks-stat--record">
        <span>本页可回放</span>
        <strong>{{ recordCount }}</strong>
        <em>飞行记录已生成</em>
      </article>
    </section>

    <div class="tasks-layout">
      <section class="panel tasks-list-panel">
        <div class="tasks-toolbar">
          <div class="tasks-tabs">
            <button
              v-for="tab in STATUS_TABS"
              :key="tab.key"
              type="button"
              class="tasks-tab"
              :class="{ 'is-active': activeFilter === tab.key }"
              @click="setFilter(tab.key)"
            >
              {{ tab.label }}
            </button>
          </div>
          <span class="tasks-toolbar__hint">
            {{ listRefreshing ? '同步中…' : '每 4 秒自动刷新' }}
          </span>
        </div>

        <p v-if="listError" class="tasks-alert">{{ listError }}</p>

        <div v-if="listLoading" class="tasks-loading">
          <span class="tasks-spinner"></span>
          <p>正在读取 FlightHub 任务列表…</p>
        </div>

        <div v-else-if="tasks.length === 0" class="tasks-empty">
          <strong>当前筛选下没有任务</strong>
          <p>切换筛选条件，或创建一个立即任务开始执行航线。</p>
          <button type="button" class="tasks-primary-button" @click="openCreate">
            新建任务
          </button>
        </div>

        <ul v-else class="task-list">
          <li
            v-for="task in tasks"
            :key="task.uuid"
            class="task-card"
            :class="{ 'is-selected': selectedTask?.uuid === task.uuid }"
          >
            <button type="button" class="task-card__main" @click="selectTask(task)">
              <div class="task-card__head">
                <div class="task-card__title">
                  <strong>{{ task.name || '未命名任务' }}</strong>
                  <span class="task-type">{{ task.taskTypeLabel }}</span>
                </div>
                <span class="status-pill" :class="statusClass(task.status)">
                  {{ task.statusLabel }}
                </span>
              </div>

              <div class="task-card__meta">
                <span>航线条 {{ task.waylineId?.slice(0, 8) || '--' }}</span>
                <span>飞机 {{ task.deviceSn || '--' }}</span>
                <span>{{ formatDateTime(task.createdAt) }}</span>
              </div>

              <div class="task-card__progress">
                <div class="task-progress">
                  <span :style="{ width: `${progressPercent(task)}%` }"></span>
                </div>
                <em>
                  <span
                    v-if="progressBadge(task.progressSource)"
                    class="task-live-badge"
                    :class="{ 'is-estimate': isEstimateSource(task.progressSource) }"
                  >
                    {{ progressBadge(task.progressSource) }}
                  </span>
                  {{ task.totalWaypoints > 0
                    ? `${task.currentWaypointIndex}/${task.totalWaypoints} 航点`
                    : '等待航点进度' }}
                  · {{ progressPercent(task) }}%
                </em>
              </div>
            </button>

            <div class="task-card__actions">
              <button
                type="button"
                class="task-action"
                :disabled="task.status !== 2 || isBusy(task)"
                @click.stop="changeStatus(task, 'pause')"
              >
                {{ isBusy(task) && busyAction === 'pause' ? '暂停中…' : '暂停' }}
              </button>
              <button
                type="button"
                class="task-action"
                :disabled="task.status !== 3 || isBusy(task)"
                @click.stop="changeStatus(task, 'resume')"
              >
                {{ isBusy(task) && busyAction === 'resume' ? '恢复中…' : '恢复' }}
              </button>
              <button
                type="button"
                class="task-action task-action--record"
                :disabled="!task.recordAvailable"
                :title="task.recordAvailable ? '打开飞行记录回放' : '任务结束后才会生成飞行记录'"
                @click.stop="openReplay(task)"
              >
                飞行记录
              </button>
            </div>
          </li>
        </ul>

        <footer v-if="tasks.length > 0" class="tasks-pagination">
          <span>第 {{ page }} / {{ totalPages }} 页 · 共 {{ pagination.total }} 条</span>
          <div>
            <button
              type="button"
              class="tasks-ghost-button"
              :disabled="page <= 1 || listLoading"
              @click="goPage(page - 1)"
            >
              上一页
            </button>
            <button
              type="button"
              class="tasks-ghost-button"
              :disabled="page >= totalPages || listLoading"
              @click="goPage(page + 1)"
            >
              下一页
            </button>
          </div>
        </footer>
      </section>

      <aside class="panel tasks-detail">
        <template v-if="selectedTask">
          <div class="tasks-detail__head">
            <div>
              <span class="tasks-detail__eyebrow">TASK DETAIL</span>
              <h2>{{ selectedTask.name || '未命名任务' }}</h2>
              <p>{{ selectedTask.uuid }}</p>
            </div>
            <span class="status-pill" :class="statusClass(selectedTask.status)">
              {{ selectedTask.statusLabel }}
            </span>
          </div>

          <div class="tasks-detail__progress">
            <div class="task-progress task-progress--large">
              <span :style="{ width: `${progressPercent(selectedTask)}%` }"></span>
            </div>
            <div>
              <strong>
                {{ progressPercent(selectedTask) }}%
                <span
                  v-if="progressBadge(selectedTask.progressSource)"
                  class="task-live-badge"
                  :class="{ 'is-estimate': isEstimateSource(selectedTask.progressSource) }"
                >
                  {{ progressBadge(selectedTask.progressSource) }}
                </span>
              </strong>
              <em>
                {{ selectedTask.currentWaypointIndex }} / {{ selectedTask.totalWaypoints }} 航点
              </em>
            </div>
          </div>

          <section class="tasks-map-card">
            <header>
              <div>
                <h3>执行地图</h3>
                <p>{{ liveMessage }}</p>
              </div>
              <span v-if="selectedLive" class="tasks-map-card__time">
                {{ formatDateTime(selectedLive.live.updatedAt) }}
              </span>
            </header>
            <TaskProgressMap
              :live="selectedLive"
              :trail="liveTrail"
              :loading="liveLoading"
            />
            <p v-if="liveError" class="tasks-alert">{{ liveError }}</p>
          </section>

          <p v-if="detailError" class="tasks-alert">{{ detailError }}</p>
          <p v-if="detailLoading" class="tasks-detail__loading">正在刷新任务详情…</p>

          <dl class="tasks-detail__grid">
            <div>
              <dt>任务类型</dt>
              <dd>{{ selectedTask.taskTypeLabel }}</dd>
            </div>
            <div>
              <dt>所属机场</dt>
              <dd>{{ selectedTask.dockSn || '--' }}</dd>
            </div>
            <div>
              <dt>执行飞机</dt>
              <dd>{{ selectedTask.deviceSn || '--' }}</dd>
            </div>
            <div>
              <dt>航线 ID</dt>
              <dd class="is-mono">{{ selectedTask.waylineId || '--' }}</dd>
            </div>
            <div>
              <dt>开始时间</dt>
              <dd>{{ formatDateTime(selectedTask.beginAt) }}</dd>
            </div>
            <div>
              <dt>结束时间</dt>
              <dd>{{ formatDateTime(selectedTask.endAt) }}</dd>
            </div>
            <div>
              <dt>航线时长</dt>
              <dd>{{ formatDuration(selectedTask.waylineDuration) }}</dd>
            </div>
            <div>
              <dt>返航高度</dt>
              <dd>{{ selectedTask.rthAltitude }} m</dd>
            </div>
            <div>
              <dt>最低电量</dt>
              <dd>{{ selectedTask.minBatteryCapacity }}%</dd>
            </div>
            <div>
              <dt>断点续飞</dt>
              <dd>{{ selectedTask.breakPointResume ? '已开启' : '未开启' }}</dd>
            </div>
            <div>
              <dt>最近更新</dt>
              <dd>{{ formatDateTime(selectedUpdatedAt) }}</dd>
            </div>
            <div>
              <dt>飞行记录</dt>
              <dd>{{ selectedTask.recordAvailable ? '可回放' : '未生成' }}</dd>
            </div>
          </dl>

          <div class="tasks-detail__actions">
            <button
              type="button"
              class="tasks-primary-button"
              :disabled="selectedTask.status !== 2 || isBusy(selectedTask)"
              @click="changeStatus(selectedTask, 'pause')"
            >
              {{ isBusy(selectedTask) && busyAction === 'pause' ? '暂停中…' : '暂停任务' }}
            </button>
            <button
              type="button"
              class="tasks-ghost-button"
              :disabled="selectedTask.status !== 3 || isBusy(selectedTask)"
              @click="changeStatus(selectedTask, 'resume')"
            >
              {{ isBusy(selectedTask) && busyAction === 'resume' ? '恢复中…' : '恢复任务' }}
            </button>
            <button
              type="button"
              class="tasks-ghost-button"
              :disabled="!selectedTask.recordAvailable"
              @click="openReplay(selectedTask)"
            >
              打开飞行记录
            </button>
          </div>

          <section class="tasks-events">
            <header>
              <h3>状态轨迹</h3>
              <span>{{ taskEvents.length }} 条事件</span>
            </header>
            <ol v-if="taskEvents.length > 0">
              <li v-for="event in selectedEvents" :key="event.eventId">
                <span class="tasks-events__dot" :class="statusClass(event.status)"></span>
                <div>
                  <strong>{{ actionLabel(event.action) }} · {{ event.statusLabel }}</strong>
                  <em>{{ formatDateTime(new Date(event.timestamp).toISOString()) }}</em>
                </div>
              </li>
            </ol>
            <p v-else class="tasks-events__empty">
              暂无任务事件。创建并执行任务后，SDK 推送的状态变更会记录在这里。
            </p>
          </section>
        </template>

        <div v-else class="tasks-detail__empty">
          <div class="tasks-detail__empty-icon">◎</div>
          <strong>选择一个任务查看详情</strong>
          <p>左侧列表展示 FlightHub SDK 中的航线任务，可在此查看状态轨迹、暂停恢复与飞行记录。</p>
        </div>
      </aside>
    </div>

    <Transition name="tasks-fade">
      <div v-if="createOpen" class="tasks-modal-layer" @click.self="closeCreate">
        <section class="tasks-modal" role="dialog" aria-modal="true">
          <header class="tasks-modal__head">
            <div>
              <span class="tasks-modal__eyebrow">CREATE MISSION</span>
              <h2>新建立即任务</h2>
              <p>立即任务创建后由底座自动下发执行，无需额外调用执行接口。</p>
            </div>
            <button type="button" class="tasks-modal__close" @click="closeCreate">关闭</button>
          </header>

          <div class="tasks-modal__body">
            <label class="tasks-field">
              <span>任务名称</span>
              <input v-model="createForm.name" type="text" placeholder="留空则自动生成 立即任务-MMdd-HHmmss" />
            </label>

            <label class="tasks-field">
              <span>执行航线</span>
              <select v-model="createForm.waylineId" :disabled="waylineLoading">
                <option value="" disabled>请选择航线</option>
                <option v-for="wayline in waylines" :key="wayline.id" :value="wayline.id">
                  {{ wayline.name }} · {{ wayline.typeLabel }}
                </option>
              </select>
            </label>
            <p v-if="waylineLoading" class="tasks-field__hint">正在读取航线库…</p>
            <p v-else-if="waylineError" class="tasks-alert">{{ waylineError }}</p>
            <p v-else-if="waylines.length === 0" class="tasks-field__hint">
              航线库为空，请先到「航线管理」创建并保存航线。
            </p>

            <div class="tasks-field-row">
              <label class="tasks-field">
                <span>返航高度（米）</span>
                <input v-model.number="createForm.rthAltitude" type="number" min="20" max="1500" />
              </label>
              <label class="tasks-field">
                <span>最低电量（%）</span>
                <input
                  v-model.number="createForm.minBatteryCapacity"
                  type="number"
                  min="5"
                  max="90"
                />
              </label>
            </div>

            <div class="tasks-device-note">
              <span>执行设备</span>
              <strong>机场 {{ DEFAULT_GATEWAY_SN }}</strong>
              <strong>飞机 {{ DEFAULT_DRONE_SN }}</strong>
            </div>

            <p v-if="createError" class="tasks-alert">{{ createError }}</p>
          </div>

          <footer class="tasks-modal__foot">
            <button type="button" class="tasks-ghost-button" :disabled="creating" @click="closeCreate">
              取消
            </button>
            <button type="button" class="tasks-primary-button" :disabled="creating" @click="submitCreate">
              {{ creating ? '创建中…' : '创建并下发' }}
            </button>
          </footer>
        </section>
      </div>
    </Transition>

    <Transition name="tasks-fade">
      <div v-if="replayOpen" class="replay-layer">
        <header class="replay-head">
          <div>
            <span class="replay-head__eyebrow">FLIGHT REPLAY</span>
            <strong>{{ replayTask?.name || '飞行记录' }}</strong>
            <em>{{ replayTask?.uuid }}</em>
          </div>
          <div class="replay-head__actions">
            <span class="replay-head__status" :class="`is-${replayStatus}`">
              {{ replayStatus === 'loading' ? '加载中' : replayStatus === 'ready' ? '回放中' : '异常' }}
            </span>
            <button type="button" class="tasks-ghost-button" @click="closeReplay">关闭回放</button>
          </div>
        </header>

        <div class="replay-body">
          <div v-if="replayStatus === 'loading'" class="replay-overlay">
            <span class="tasks-spinner"></span>
            <strong>正在加载飞行记录组件</strong>
            <p>Cesium 与 FlyDataReplay 首次加载需要一些时间。</p>
          </div>
          <div v-else-if="replayStatus === 'error'" class="replay-overlay replay-overlay--error">
            <strong>飞行记录加载失败</strong>
            <p>{{ replayError }}</p>
            <button
              v-if="replayTask"
              type="button"
              class="tasks-primary-button"
              @click="openReplay(replayTask)"
            >
              重新加载
            </button>
          </div>

          <div class="fh2-container replay-fh2">
            <div id="wayline-header"></div>
            <div class="project-details">
              <div id="project-middle-container"></div>
              <div id="project-right-micro-app" class="right-micro-app">
                <div class="maps-micro-app">
                  <div id="project-map-app-placeholder" class="map-app-placeholder">
                    <div id="map-app-global" class="map-app-container"></div>
                  </div>
                </div>
                <div id="fly-data-app-container"></div>
              </div>
            </div>
          </div>
        </div>
      </div>
    </Transition>

    <Transition name="tasks-fade">
      <div v-if="toast" class="tasks-toast" :class="`is-${toast.tone}`">
        {{ toast.message }}
      </div>
    </Transition>
  </div>
</template>

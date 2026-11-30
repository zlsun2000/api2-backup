<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import {
  DEFAULT_DRONE_SN,
  DEFAULT_GATEWAY_SN,
  FH2_FRONT_HOST,
  FH2_PAAS_JS,
  FH2_SERVER_HOST,
  FH2_WSS_URL,
  createFh2Auth,
  prepareFh2Token,
} from '../config/fh2'
import {
  fetchDeviceOsd,
  fetchDeviceSnapshot,
  type OsdResponse,
  type SnapshotResponse,
} from '../api/devices'
import { loadScriptOnce, waitForGlobal } from '../composables/useExternalSdk'

type LoadStatus = 'loading' | 'ready' | 'error'
type CustomSource = 'topBar' | 'leftToolbar'

const route = useRoute()

function routeValue(value: unknown, fallback: string): string {
  return typeof value === 'string' && value.trim() ? value.trim() : fallback
}

const gatewaySn = routeValue(route.query.gateway_sn, DEFAULT_GATEWAY_SN)
const droneSn = routeValue(route.query.drone_sn, DEFAULT_DRONE_SN)

const status = ref<LoadStatus>('loading')
const errorMessage = ref('')
const showCustom = ref(false)
const customSource = ref<CustomSource>('topBar')
const customOpenCount = ref(0)
const airportSnapshot = ref<SnapshotResponse | null>(null)
const droneSnapshot = ref<SnapshotResponse | null>(null)
const droneOsd = ref<OsdResponse | null>(null)
const telemetryError = ref('')
const telemetryUpdatedAt = ref<number | null>(null)

let disposed = false
let cockpitStarted = false
let mountedHandler: (() => void) | null = null
let readyTimer: number | null = null
let guardTimer: number | null = null
let readinessPoller: number | null = null
let telemetryTimer: number | null = null
let beforeUnloadHandler: ((event: BeforeUnloadEvent) => void) | null = null

const customTitle = computed(() =>
  customSource.value === 'topBar' ? '任务简报' : '飞行检查单',
)
const customSourceText = computed(() =>
  customSource.value === 'topBar'
    ? '由驾驶舱 TopBar 自定义按钮打开'
    : '由主画面 leftToolbar 自定义按钮打开',
)
const droneOnline = computed(() => droneSnapshot.value?.online ?? false)
const airportOnline = computed(() => airportSnapshot.value?.online ?? false)
const droneFields = computed(() => droneSnapshot.value?.fields.slice(0, 10) ?? [])
const airportFields = computed(() => airportSnapshot.value?.fields.slice(0, 8) ?? [])
const recentChanges = computed(() => droneOsd.value?.changes.slice(0, 5) ?? [])

function formatTime(value?: number | null): string {
  if (!value) {
    return '--'
  }
  const millis = value < 1_000_000_000_000 ? value * 1000 : value
  return new Intl.DateTimeFormat('zh-CN', {
    hour12: false,
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  }).format(new Date(millis))
}

function openCustom(source: CustomSource) {
  customSource.value = source
  customOpenCount.value += 1
  showCustom.value = true
}

function closeCustom() {
  showCustom.value = false
}

async function loadTelemetry() {
  const [airportResult, droneResult, osdResult] = await Promise.allSettled([
    fetchDeviceSnapshot(gatewaySn),
    fetchDeviceSnapshot(droneSn),
    fetchDeviceOsd(droneSn, 12),
  ])
  if (disposed) {
    return
  }
  if (airportResult.status === 'fulfilled') {
    airportSnapshot.value = airportResult.value
  }
  if (droneResult.status === 'fulfilled') {
    droneSnapshot.value = droneResult.value
  }
  if (osdResult.status === 'fulfilled') {
    droneOsd.value = osdResult.value
  }
  const fulfilled = [airportResult, droneResult, osdResult].filter(
    (result) => result.status === 'fulfilled',
  )
  telemetryError.value =
    fulfilled.length === 0 ? '遥测接口暂不可用，请确认后端可访问 FlightHub 底座' : ''
  telemetryUpdatedAt.value = Date.now()
}

function markReady() {
  if (disposed || status.value === 'ready') {
    return
  }
  status.value = 'ready'
  releaseBeforeUnloadGuard()
  if (readyTimer !== null) {
    window.clearTimeout(readyTimer)
    readyTimer = null
  }
  if (readinessPoller !== null) {
    window.clearInterval(readinessPoller)
    readinessPoller = null
  }
}

function installBeforeUnloadGuard() {
  releaseBeforeUnloadGuard()
  beforeUnloadHandler = (event: BeforeUnloadEvent) => {
    event.preventDefault()
    event.returnValue = ''
  }
  window.addEventListener('beforeunload', beforeUnloadHandler)
  guardTimer = window.setTimeout(releaseBeforeUnloadGuard, 15_000)
}

function releaseBeforeUnloadGuard() {
  if (beforeUnloadHandler) {
    window.removeEventListener('beforeunload', beforeUnloadHandler)
    beforeUnloadHandler = null
  }
  if (guardTimer !== null) {
    window.clearTimeout(guardTimer)
    guardTimer = null
  }
}

async function launchCockpit() {
  status.value = 'loading'
  errorMessage.value = ''
  document.body.classList.add('set-change-color')

  try {
    prepareFh2Token()
    await loadScriptOnce(FH2_PAAS_JS, { fh2: '' })
    if (disposed) {
      return
    }

    if (!window.FH2) {
      // paas.js 通过 DOMContentLoaded 注入 paas-core；SPA 内晚于该事件加载时补发一次。
      document.dispatchEvent(new Event('DOMContentLoaded', { bubbles: true }))
    }
    // paas.js 注入的 paas-core 约 22MB，公网首次加载可能需要更长时间。
    const fh2 = await waitForGlobal(() => window.FH2, 90_000, 'FH2 paas.js')
    if (disposed) {
      return
    }

    const auth = createFh2Auth()
    fh2.initConfig({
      serverUrl: FH2_SERVER_HOST,
      wssUrl: FH2_WSS_URL,
      hostUrl: FH2_FRONT_HOST,
    })
    fh2.initNotifyCenter(FH2_WSS_URL, auth)
    fh2.loadMap(FH2_SERVER_HOST, auth, FH2_WSS_URL)

    if (mountedHandler) {
      fh2.unsubscribe?.('cockpit:mounted', mountedHandler)
    }
    const handler = () => markReady()
    mountedHandler = handler
    fh2.subscribe?.('cockpit:mounted', handler)

    installBeforeUnloadGuard()
    cockpitStarted = true
    fh2.loadCockpit('cockpit-app-container', {
      gateway_sn: gatewaySn,
      drone_sn: droneSn,
      map: true,
      cockpitConfig: {
        modules: {
          deviceList: { visible: false },
          topBar: {
            features: {
              wayline: true,
              customButtons: [
                {
                  id: 'starlink-brief',
                  name: '任务简报',
                  tips: '查看苍穹星链自定义任务简报',
                  cb: () => openCustom('topBar'),
                },
              ],
            },
          },
          mainLive: {
            features: {
              leftToolbar: { visible: true },
              footerItems: {
                customButtons: [
                  {
                    id: 'starlink-checklist',
                    name: '飞行检查',
                    tips: '查看实时飞行状态与检查单',
                    cb: () => openCustom('leftToolbar'),
                  },
                ],
              },
            },
          },
        },
        waylinePlanUrl: `${window.location.origin}/wayline-editor`,
      },
    })

    // cockpit:mounted 并非所有版本都会触发，容器出现内容或超时后兜底隐藏加载层。
    readyTimer = window.setTimeout(markReady, 12_000)
    readinessPoller = window.setInterval(() => {
      const container = document.getElementById('cockpit-app-container')
      if (container && container.childElementCount > 0) {
        markReady()
      }
    }, 500)
  } catch (error) {
    if (disposed) {
      return
    }
    status.value = 'error'
    releaseBeforeUnloadGuard()
    errorMessage.value = error instanceof Error ? error.message : String(error)
  }
}

function disposeCockpit() {
  disposed = true
  if (readyTimer !== null) {
    window.clearTimeout(readyTimer)
    readyTimer = null
  }
  if (readinessPoller !== null) {
    window.clearInterval(readinessPoller)
    readinessPoller = null
  }
  if (telemetryTimer !== null) {
    window.clearInterval(telemetryTimer)
    telemetryTimer = null
  }
  releaseBeforeUnloadGuard()
  if (mountedHandler) {
    try {
      window.FH2?.unsubscribe?.('cockpit:mounted', mountedHandler)
    } catch {
      // 卸载阶段忽略 SDK 异常
    }
    mountedHandler = null
  }
  if (cockpitStarted) {
    try {
      window.FH2?.destroyCockpit()
    } catch {
      // 卸载阶段忽略 SDK 异常
    }
    cockpitStarted = false
  }
  document.body.classList.remove('set-change-color')
}

onMounted(() => {
  void launchCockpit()
  void loadTelemetry()
  telemetryTimer = window.setInterval(loadTelemetry, 3_000)
})

onUnmounted(disposeCockpit)
</script>

<template>
  <div class="cockpit-page workspace-page">
    <header class="workspace-head">
      <div class="workspace-head__main">
        <p class="module-page__eyebrow">COCKPIT / LIVE OPERATION</p>
        <h1 class="module-page__title">驾驶舱</h1>
        <p class="workspace-head__sub">
          机场 {{ gatewaySn }} · 飞机 {{ droneSn }} · 实时视频、飞行状态与地图控制。
        </p>
      </div>
      <div class="workspace-head__actions">
        <span v-if="status === 'ready'" class="live-badge" :class="`live-badge--${droneOnline ? 'live' : 'off'}`">
          <i></i>{{ droneOnline ? '实时遥测 · 飞机在线' : '实时遥测 · 飞机离线' }}
        </span>
        <span v-else class="live-badge live-badge--warn">
          <i></i>{{ status === 'loading' ? '驾驶舱加载中' : '驾驶舱未就绪' }}
        </span>
        <span class="workspace-chip workspace-chip--mono">
          {{ formatTime(telemetryUpdatedAt) }}
        </span>
      </div>
    </header>

    <div class="workspace-stage cockpit-stage">
      <div
        v-if="status !== 'ready'"
        class="cockpit-loading"
        :class="{ 'cockpit-loading--error': status === 'error' }"
      >
        <template v-if="status === 'loading'">
          <div class="cockpit-loading__spinner" aria-hidden="true"></div>
          <div>
            <strong>正在加载驾驶舱</strong>
            <p>机场 {{ gatewaySn }} · 飞机 {{ droneSn }}</p>
            <p class="cockpit-loading__hint">实时视频、飞行状态与地图由 FlightHub 驾驶舱组件提供</p>
          </div>
        </template>
        <template v-else-if="status === 'error'">
          <div class="cockpit-loading__icon">!</div>
          <div>
            <strong>驾驶舱加载失败</strong>
            <p>{{ errorMessage }}</p>
            <button type="button" class="cockpit-loading__retry" @click="launchCockpit">
              重新加载
            </button>
          </div>
        </template>
      </div>

      <div
        class="fh2-container cockpit-fh2-container"
        :class="{ 'cockpit-fh2-container--hidden': status === 'error' }"
      >
        <div id="cockpit-header-container"></div>
        <div class="project-details router-cockpit">
          <div id="project-app-container"></div>
          <div id="project-middle-container"></div>
          <div id="project-right-micro-app" class="right-micro-app">
            <div class="maps-micro-app">
              <div class="cockpit-left-border-container"></div>
              <div id="project-map-app-placeholder" class="map-app-placeholder">
                <div class="cockpit-dock-live-container"></div>
                <div id="map-app-global" class="map-app-container"></div>
                <div class="cockpit-bottom-border-container"></div>
              </div>
            </div>
            <div class="project-right">
              <div id="cockpit-app-container"></div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <Teleport to="body">
      <Transition name="cockpit-overlay">
        <div v-if="showCustom" class="cockpit-custom-overlay" @click.self="closeCustom">
          <section class="cockpit-custom-panel" role="dialog" aria-modal="true">
            <header class="cockpit-custom-panel__head">
              <div>
                <span class="cockpit-custom-panel__eyebrow">CUSTOM CONTENT</span>
                <h2>{{ customTitle }}</h2>
                <p>{{ customSourceText }} · 已打开 {{ customOpenCount }} 次</p>
              </div>
              <button type="button" class="cockpit-custom-panel__close" @click="closeCustom">
                关闭
              </button>
            </header>

            <div class="cockpit-custom-panel__body">
              <div class="cockpit-custom-summary">
                <article>
                  <span>机场</span>
                  <strong>{{ airportSnapshot?.name || gatewaySn }}</strong>
                  <em :class="airportOnline ? 'is-online' : 'is-offline'">
                    {{ airportOnline ? '在线' : '离线' }}
                  </em>
                </article>
                <article>
                  <span>飞机</span>
                  <strong>{{ droneSnapshot?.name || droneSn }}</strong>
                  <em :class="droneOnline ? 'is-online' : 'is-offline'">
                    {{ droneOnline ? '在线' : '离线' }}
                  </em>
                </article>
              </div>

              <p v-if="telemetryError" class="cockpit-custom-panel__alert">
                {{ telemetryError }}
              </p>

              <section class="cockpit-custom-section">
                <h3>实时飞行状态</h3>
                <div v-if="droneFields.length" class="cockpit-status-grid">
                  <div v-for="field in droneFields" :key="field.key" class="cockpit-status-item">
                    <span>{{ field.label }}</span>
                    <strong>{{ field.value }}</strong>
                  </div>
                </div>
                <p v-else class="cockpit-custom-panel__empty">等待飞机遥测数据…</p>
              </section>

              <section class="cockpit-custom-section">
                <h3>机场状态</h3>
                <div v-if="airportFields.length" class="cockpit-status-grid">
                  <div v-for="field in airportFields" :key="field.key" class="cockpit-status-item">
                    <span>{{ field.label }}</span>
                    <strong>{{ field.value }}</strong>
                  </div>
                </div>
                <p v-else class="cockpit-custom-panel__empty">等待机场遥测数据…</p>
              </section>

              <section class="cockpit-custom-section">
                <h3>最近 OSD 变更</h3>
                <ul v-if="recentChanges.length" class="cockpit-change-list">
                  <li v-for="change in recentChanges" :key="change.id">
                    <span>{{ change.label }}</span>
                    <em>{{ change.oldValue || '—' }} → {{ change.newValue || '—' }}</em>
                    <time>{{ formatTime(change.timestamp) }}</time>
                  </li>
                </ul>
                <p v-else class="cockpit-custom-panel__empty">暂无 OSD 变更记录。</p>
              </section>

              <div class="cockpit-custom-note">
                这是通过 cloudapi2-frontend-component 驾驶舱配置注入的自定义内容，
                不修改驾驶舱内部 DOM。遥测数据来自自建后端设备管理接口。
              </div>
            </div>
          </section>
        </div>
      </Transition>
    </Teleport>
  </div>
</template>

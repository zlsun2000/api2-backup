<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import DashboardMap from '../components/DashboardMap.vue'
import {
  fetchDashboardOverview,
  type DashboardDevice,
  type DashboardOverview,
  type DeviceStats,
} from '../api/dashboard'

const overview = ref<DashboardOverview | null>(null)
const error = ref('')
const loading = ref(true)
const refreshing = ref(false)
const lastUpdated = ref<Date | null>(null)

let inFlight = false
let timer: number | undefined

const airports = computed(() => overview.value?.airports ?? null)
const aircraft = computed(() => overview.value?.aircraft ?? null)
const devices = computed(() => overview.value?.devices ?? [])
const locatedCount = computed(
  () =>
    devices.value.filter(
      (device) =>
        typeof device.latitude === 'number' && typeof device.longitude === 'number',
    ).length,
)
const onlineTotal = computed(() =>
  overview.value ? overview.value.airports.online + overview.value.aircraft.online : null,
)

const statusMeta = computed(() => {
  const status = overview.value?.status
  if (status === 'LIVE') return { label: '实时数据', tone: 'live' }
  if (status === 'CONNECTING') return { label: '连接中', tone: 'warn' }
  if (status === 'DEGRADED') return { label: '刷新异常', tone: 'warn' }
  if (status === 'DISABLED') return { label: 'SDK 已禁用', tone: 'off' }
  return { label: '等待数据', tone: 'off' }
})

async function load() {
  if (inFlight) {
    return
  }
  inFlight = true
  refreshing.value = true
  error.value = ''
  try {
    overview.value = await fetchDashboardOverview()
    lastUpdated.value = new Date()
  } catch (cause) {
    if (cause instanceof DOMException && cause.name === 'AbortError') {
      error.value = 'SDK 数据请求超时，请确认本地底座可访问'
    } else if (cause instanceof Error) {
      error.value = cause.message
    } else {
      error.value = '无法读取 SDK 数据'
    }
  } finally {
    inFlight = false
    loading.value = false
    refreshing.value = false
  }
}

function onlinePercent(stats: DeviceStats | null): string {
  if (!stats || stats.total === 0) {
    return '0%'
  }
  return `${Math.round((stats.online / stats.total) * 100)}%`
}

function formatCoord(device: DashboardDevice): string {
  if (typeof device.latitude !== 'number' || typeof device.longitude !== 'number') {
    return '位置未知'
  }
  return `${device.latitude.toFixed(5)}, ${device.longitude.toFixed(5)}`
}

function sourceLabel(source: string | null): string {
  if (source === 'dock-osd') return '机场 OSD'
  if (source === 'aircraft-osd') return '飞机 OSD'
  if (source === 'parent-dock') return '随属机场'
  return '等待定位'
}

function formatTime(value: Date | string | null): string {
  if (!value) {
    return '—'
  }
  const date = value instanceof Date ? value : new Date(value)
  if (Number.isNaN(date.getTime())) {
    return '—'
  }
  return new Intl.DateTimeFormat('zh-CN', {
    hour12: false,
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  }).format(date)
}

onMounted(() => {
  void load()
  timer = window.setInterval(() => void load(), 10_000)
})

onBeforeUnmount(() => {
  if (timer !== undefined) {
    window.clearInterval(timer)
    timer = undefined
  }
})
</script>

<template>
  <section class="dashboard-page">
    <header class="dashboard-head">
      <div>
        <p class="module-page__eyebrow">OVERVIEW / DASHBOARD</p>
        <h1 class="module-page__title">数据看板</h1>
        <p class="dashboard-head__sub">
          本地 FlightHub SDK 实时统计，机场与飞机在线状态和位置均来自真实设备推送
        </p>
      </div>
      <div class="dashboard-head__actions">
        <span class="live-badge" :class="`live-badge--${statusMeta.tone}`">
          <i></i>{{ statusMeta.label }}
        </span>
        <button class="refresh-button" type="button" :disabled="refreshing" @click="load">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9">
            <path d="M20 11a8 8 0 1 0-2.3 5.7" />
            <path d="M20 4v7h-7" />
          </svg>
          {{ refreshing ? '刷新中' : '立即刷新' }}
        </button>
      </div>
    </header>

    <div v-if="error" class="dashboard-alert" :class="{ 'dashboard-alert--soft': overview }">
      <strong>{{ overview ? '上次刷新失败' : '无法读取 SDK 数据' }}</strong>
      <span>{{ error }}</span>
    </div>

    <div v-if="overview && !overview.live && !error" class="dashboard-alert dashboard-alert--soft">
      <strong>等待实时数据</strong>
      <span>{{ overview.message }}</span>
    </div>

    <div v-if="loading && !overview" class="dashboard-loading">
      <span class="dashboard-loading__spinner"></span>
      <div>
        <strong>正在连接本地 FlightHub 底座</strong>
        <p>通过 SDK 拉取真实设备列表与 OSD 定位，不使用演示数据。</p>
      </div>
    </div>

    <div class="stat-grid">
      <article class="stat-card stat-card--airport">
        <div class="stat-card__head">
          <span class="stat-card__icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8">
              <circle cx="12" cy="12" r="8.2" />
              <path d="M9 8.2v7.6M15 8.2v7.6M9 12h6" />
            </svg>
          </span>
          <div class="stat-card__title">
            <span>机场</span>
            <small>共 {{ airports?.total ?? '—' }} 座</small>
          </div>
          <span class="stat-card__rate">在线率 {{ onlinePercent(airports) }}</span>
        </div>
        <div class="stat-card__split">
          <div class="stat-card__figure">
            <strong>{{ airports?.online ?? '—' }}</strong>
            <span><i class="dot dot--online"></i>在线</span>
          </div>
          <div class="stat-card__figure stat-card__figure--offline">
            <strong>{{ airports?.offline ?? '—' }}</strong>
            <span><i class="dot dot--offline"></i>离线</span>
          </div>
        </div>
        <div class="stat-card__bar"><span :style="{ width: onlinePercent(airports) }"></span></div>
      </article>

      <article class="stat-card stat-card--aircraft">
        <div class="stat-card__head">
          <span class="stat-card__icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7">
              <rect x="8" y="9" width="8" height="6" rx="2" />
              <path d="M5.2 5.2l3.4 3.4M18.8 5.2l-3.4 3.4M5.2 18.8l3.4-3.4M18.8 18.8l-3.4-3.4" />
              <circle cx="4.2" cy="4.2" r="1.8" />
              <circle cx="19.8" cy="4.2" r="1.8" />
              <circle cx="4.2" cy="19.8" r="1.8" />
              <circle cx="19.8" cy="19.8" r="1.8" />
            </svg>
          </span>
          <div class="stat-card__title">
            <span>飞机</span>
            <small>共 {{ aircraft?.total ?? '—' }} 架</small>
          </div>
          <span class="stat-card__rate">在线率 {{ onlinePercent(aircraft) }}</span>
        </div>
        <div class="stat-card__split">
          <div class="stat-card__figure">
            <strong>{{ aircraft?.online ?? '—' }}</strong>
            <span><i class="dot dot--online"></i>在线</span>
          </div>
          <div class="stat-card__figure stat-card__figure--offline">
            <strong>{{ aircraft?.offline ?? '—' }}</strong>
            <span><i class="dot dot--offline"></i>离线</span>
          </div>
        </div>
        <div class="stat-card__bar"><span :style="{ width: onlinePercent(aircraft) }"></span></div>
      </article>

      <article class="stat-card stat-card--coverage">
        <div class="stat-card__head">
          <span class="stat-card__icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7">
              <path d="M12 21s6-5.2 6-10a6 6 0 1 0-12 0c0 4.8 6 10 6 10Z" />
              <circle cx="12" cy="11" r="2.2" />
            </svg>
          </span>
          <div class="stat-card__title">
            <span>定位覆盖</span>
            <small>共 {{ devices.length }} 台关注设备</small>
          </div>
        </div>
        <div class="coverage-row">
          <strong>{{ locatedCount }}<span>/ {{ devices.length }}</span></strong>
          <p>已上报经纬度的机场与飞机</p>
        </div>
        <div class="stat-card__bar stat-card__bar--coverage">
          <span
            :style="{
              width: devices.length ? `${Math.round((locatedCount / devices.length) * 100)}%` : '0%',
            }"
          ></span>
        </div>
      </article>
    </div>

    <div class="dashboard-grid">
      <section class="panel panel--map">
        <div class="panel__head">
          <div>
            <h2>设备地图</h2>
            <p>机场为方形标记，飞机为圆形标记；同址设备会轻微错开展示</p>
          </div>
          <span class="panel__meta">{{ locatedCount }} 个定位点</span>
        </div>
        <DashboardMap :devices="devices" />
      </section>

      <section class="panel panel--list">
        <div class="panel__head">
          <div>
            <h2>实时设备</h2>
            <p>在线 {{ onlineTotal ?? '—' }} 台 · 全部为 SDK 实时状态</p>
          </div>
          <span class="panel__meta">{{ devices.length }} 台</span>
        </div>

        <div v-if="devices.length" class="device-list">
          <article
            v-for="device in devices"
            :key="device.sn"
            class="device-row"
            :class="{ 'device-row--offline': !device.online }"
          >
            <span class="device-row__dot" :class="device.online ? 'is-online' : 'is-offline'"></span>
            <div class="device-row__body">
              <div class="device-row__title">
                <strong>{{ device.name }}</strong>
                <span class="device-row__tag" :class="`device-row__tag--${device.category}`">
                  {{ device.category === 'airport' ? '机场' : '飞机' }}
                </span>
                <span class="device-row__state">{{ device.online ? '在线' : '离线' }}</span>
              </div>
              <p class="device-row__nick">
                {{ device.nickname || '未命名' }} · SN {{ device.sn }}
              </p>
              <div class="device-row__meta">
                <span>{{ formatCoord(device) }}</span>
                <span>{{ sourceLabel(device.locationSource) }}</span>
                <span v-if="device.modelKey">型号 {{ device.modelKey }}</span>
              </div>
            </div>
          </article>
        </div>
        <div v-else class="dashboard-empty">
          <strong>暂无机场或飞机</strong>
          <p>SDK 已连接时会自动展示底座下的真实设备。</p>
        </div>
      </section>
    </div>

    <footer class="dashboard-foot">
      <span>
        数据源：DJI FlightHub SDK ·
        {{ overview?.message || '等待连接本地底座' }}
      </span>
      <span>
        最近刷新 {{ formatTime(lastUpdated) }}
        <template v-if="overview?.generatedAt"> · 服务端 {{ formatTime(overview.generatedAt) }}</template>
      </span>
    </footer>
  </section>
</template>

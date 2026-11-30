<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import DeviceTreeNode from '../components/DeviceTreeNode.vue'
import {
  fetchDeviceDetail,
  fetchDeviceEvents,
  fetchDeviceOsd,
  fetchDeviceSnapshot,
  fetchDeviceTopology,
  refreshDeviceTopology,
  type DeviceDetailResponse,
  type DeviceEvent,
  type DeviceSummary,
  type OsdResponse,
  type SnapshotResponse,
  type TopologyNode,
  type TopologyResponse,
} from '../api/devices'

const topology = ref<TopologyResponse | null>(null)
const selectedSn = ref<string | null>(null)
const detail = ref<DeviceDetailResponse | null>(null)
const snapshot = ref<SnapshotResponse | null>(null)
const osd = ref<OsdResponse | null>(null)
const events = ref<DeviceEvent[]>([])

const loading = ref(true)
const refreshing = ref(false)
const topologyError = ref('')
const detailError = ref('')
const lastUpdated = ref<Date | null>(null)

let topologyTimer: number | undefined
let detailTimer: number | undefined
let topologyInFlight = false
let detailInFlight = false

const devices = computed(() => topology.value?.devices ?? [])
const subscriptions = computed(() => topology.value?.subscriptions ?? null)
const selectedDevice = computed<DeviceSummary | null>(() => {
  if (!selectedSn.value) {
    return null
  }
  return devices.value.find((device) => device.sn === selectedSn.value) ?? null
})
const selectedLabel = computed(() => {
  const device = selectedDevice.value
  if (!device) {
    return '未选择设备'
  }
  return device.nickname || device.name
})
const onlineDevices = computed(() => devices.value.filter((device) => device.online).length)
const airportCount = computed(
  () => devices.value.filter((device) => device.category === 'airport').length,
)
const droneCount = computed(
  () => devices.value.filter((device) => device.category === 'drone').length,
)
const gatewayCount = computed(
  () => devices.value.filter((device) => device.category === 'gateway').length,
)

const subscriptionBadge = computed(() => {
  if (!topology.value) {
    return { label: '等待 SDK', tone: 'off' }
  }
  if (topology.value.subscriptions.subscribed) {
    return { label: '设备 / 拓扑事件已订阅', tone: 'live' }
  }
  return { label: '事件订阅中', tone: 'warn' }
})

const detailModelName = computed(() => {
  const model = detail.value?.detail?.modelInfo
  if (!model) {
    return selectedDevice.value?.modelKey || '—'
  }
  return model.name || model.key || selectedDevice.value?.modelKey || '—'
})

const subDevices = computed(() => detail.value?.detail?.subDevices ?? [])

function flatten(nodes: TopologyNode[]): DeviceSummary[] {
  const result: DeviceSummary[] = []
  const visit = (items: TopologyNode[]) => {
    for (const node of items) {
      result.push({
        sn: node.sn,
        name: node.name,
        nickname: node.nickname,
        deviceClass: node.deviceClass,
        category: node.category,
        modelKey: node.modelKey,
        online: node.online,
        parentSns: node.parentSns,
      })
      visit(node.children)
    }
  }
  visit(nodes)
  return result
}

function chooseDefault(data: TopologyResponse): string | null {
  const all = flatten(data.roots)
  const candidates = all.length ? all : data.devices
  return (
    candidates.find((device) => device.category === 'airport' && device.online)?.sn ??
    candidates.find((device) => device.category === 'airport')?.sn ??
    candidates.find((device) => device.category === 'drone' && device.online)?.sn ??
    candidates[0]?.sn ??
    null
  )
}

async function loadTopology(force = false) {
  if (topologyInFlight) {
    return
  }
  topologyInFlight = true
  refreshing.value = true
  topologyError.value = ''
  try {
    if (force) {
      await refreshDeviceTopology()
    }
    const data = await fetchDeviceTopology(force)
    topology.value = data
    if (!selectedSn.value || !data.devices.some((device) => device.sn === selectedSn.value)) {
      selectedSn.value = chooseDefault(data)
    }
  } catch (cause) {
    topologyError.value = cause instanceof Error ? cause.message : '读取设备拓扑失败'
  } finally {
    topologyInFlight = false
    refreshing.value = false
    loading.value = false
  }
}

async function loadSelected() {
  const sn = selectedSn.value
  if (!sn || detailInFlight) {
    return
  }
  detailInFlight = true
  detailError.value = ''
  try {
    const [detailResult, snapshotResult, osdResult, eventsResult] = await Promise.allSettled([
      fetchDeviceDetail(sn),
      fetchDeviceSnapshot(sn),
      fetchDeviceOsd(sn, 60),
      fetchDeviceEvents(120),
    ])
    if (sn !== selectedSn.value) {
      return
    }
    if (detailResult.status === 'fulfilled') {
      detail.value = detailResult.value
    } else {
      detail.value = null
      detailError.value =
        detailResult.reason instanceof Error ? detailResult.reason.message : '读取设备详情失败'
    }
    if (snapshotResult.status === 'fulfilled') {
      snapshot.value = snapshotResult.value
    } else {
      snapshot.value = null
    }
    if (osdResult.status === 'fulfilled') {
      osd.value = osdResult.value
    } else {
      osd.value = null
    }
    if (eventsResult.status === 'fulfilled') {
      events.value = eventsResult.value.events
    }
    lastUpdated.value = new Date()
  } finally {
    detailInFlight = false
  }
}

function selectDevice(sn: string) {
  if (sn === selectedSn.value) {
    return
  }
  selectedSn.value = sn
}

function formatTime(value: number | string | Date | null, withDate = true): string {
  if (value === null || value === undefined || value === '') {
    return '—'
  }
  const raw =
    typeof value === 'number' && value > 0 && value < 1_000_000_000_000
      ? value * 1000
      : value
  const date = raw instanceof Date ? raw : new Date(raw)
  if (Number.isNaN(date.getTime()) || date.getTime() <= 0) {
    return '—'
  }
  return new Intl.DateTimeFormat('zh-CN', {
    hour12: false,
    ...(withDate ? { month: '2-digit', day: '2-digit' } : {}),
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  }).format(date)
}

function formatAddTime(seconds: number | null): string {
  if (!seconds || seconds <= 0) {
    return '—'
  }
  return formatTime(seconds * 1000)
}

function categoryText(category: string | null): string {
  if (category === 'airport') return '机场'
  if (category === 'drone') return '飞机'
  if (category === 'gateway') return '网关'
  return '设备'
}

function eventTone(type: string): string {
  if (type === 'ONLINE_CHANGE') return 'online'
  if (type === 'TOPOLOGY_CHANGE') return 'topo'
  if (type === 'WORKSPACE_DEVICE_CHANGE') return 'device'
  return 'other'
}

function eventLabel(type: string): string {
  if (type === 'ONLINE_CHANGE') return '在线状态'
  if (type === 'TOPOLOGY_CHANGE') return '拓扑变更'
  if (type === 'WORKSPACE_DEVICE_CHANGE') return '设备变更'
  return type
}

watch(selectedSn, () => {
  detail.value = null
  snapshot.value = null
  osd.value = null
  void loadSelected()
})

onMounted(async () => {
  await loadTopology()
  await loadSelected()
  topologyTimer = window.setInterval(() => void loadTopology(), 10_000)
  detailTimer = window.setInterval(() => void loadSelected(), 3_000)
})

onBeforeUnmount(() => {
  if (topologyTimer !== undefined) {
    window.clearInterval(topologyTimer)
    topologyTimer = undefined
  }
  if (detailTimer !== undefined) {
    window.clearInterval(detailTimer)
    detailTimer = undefined
  }
})
</script>

<template>
  <section class="devices-page">
    <header class="dashboard-head">
      <div>
        <p class="module-page__eyebrow">FLEET / DEVICES</p>
        <h1 class="module-page__title">设备管理</h1>
        <p class="dashboard-head__sub">
          左侧为 FlightHub SDK 实时拓扑树，右侧展示设备详情、状态快照、OSD 遥测与变更记录
        </p>
      </div>
      <div class="dashboard-head__actions">
        <span class="live-badge" :class="`live-badge--${subscriptionBadge.tone}`">
          <i></i>{{ subscriptionBadge.label }}
        </span>
        <button class="refresh-button" type="button" :disabled="refreshing" @click="loadTopology(true)">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9">
            <path d="M20 11a8 8 0 1 0-2.3 5.7" />
            <path d="M20 4v7h-7" />
          </svg>
          {{ refreshing ? '刷新中' : '刷新拓扑' }}
        </button>
      </div>
    </header>

    <div v-if="topologyError" class="dashboard-alert">
      <strong>无法读取设备拓扑</strong>
      <span>{{ topologyError }}</span>
    </div>

    <div v-if="loading && !topology" class="dashboard-loading">
      <span class="dashboard-loading__spinner"></span>
      <div>
        <strong>正在读取 FlightHub 设备拓扑</strong>
        <p>拓扑、设备详情与 OSD 均来自 SDK 实时数据。</p>
      </div>
    </div>

    <div class="devices-workspace">
      <section class="panel panel--topology">
        <div class="panel__head">
          <div>
            <h2>设备拓扑</h2>
            <p>
              共 {{ devices.length }} 台设备 · 在线 {{ onlineDevices }} 台
            </p>
          </div>
          <span class="panel__meta">{{ airportCount }} 机场 · {{ droneCount }} 飞机</span>
        </div>

        <div class="topology-summary">
          <span><i class="topo-summary__dot topo-summary__dot--airport"></i>机场 {{ airportCount }}</span>
          <span><i class="topo-summary__dot topo-summary__dot--drone"></i>飞机 {{ droneCount }}</span>
          <span><i class="topo-summary__dot topo-summary__dot--gateway"></i>网关 {{ gatewayCount }}</span>
        </div>

        <div v-if="topology?.roots.length" class="topology-tree">
          <ul class="topo-node__children topo-node__children--root">
            <DeviceTreeNode
              v-for="root in topology.roots"
              :key="root.sn"
              :node="root"
              :selected-sn="selectedSn"
              @select="selectDevice"
            />
          </ul>
        </div>
        <div v-else-if="!loading" class="dashboard-empty">
          <strong>暂无设备拓扑</strong>
          <p>{{ topology?.message || 'SDK 连接后会展示机场、飞机与网关的层级关系。' }}</p>
        </div>

        <div class="topology-footer">
          <div class="topology-listen">
            <span>listenWorkspaceDeviceChanged</span>
            <strong>#{{ subscriptions?.deviceChangeListenId ?? '—' }}</strong>
          </div>
          <div class="topology-listen">
            <span>listenDeviceTopoChanged</span>
            <strong>#{{ subscriptions?.topoChangeListenId ?? '—' }}</strong>
          </div>
          <p>{{ topology?.message || '等待 SDK 订阅' }}</p>
        </div>
      </section>

      <div class="devices-detail-stack">
        <section v-if="selectedDevice" class="panel panel--device">
          <div class="device-hero">
            <span
              class="device-hero__icon"
              :class="`device-hero__icon--${selectedDevice.category}`"
              aria-hidden="true"
            >
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7">
                <g v-if="selectedDevice.category === 'airport'">
                  <circle cx="12" cy="12" r="8.2" />
                  <path d="M9 8.2v7.6M15 8.2v7.6M9 12h6" />
                </g>
                <g v-else-if="selectedDevice.category === 'drone'">
                  <circle cx="4.8" cy="4.8" r="1.7" />
                  <circle cx="19.2" cy="4.8" r="1.7" />
                  <circle cx="4.8" cy="19.2" r="1.7" />
                  <circle cx="19.2" cy="19.2" r="1.7" />
                  <rect x="8.6" y="9.6" width="6.8" height="4.8" rx="1.6" />
                  <path d="M5.6 5.6l3 3M18.4 5.6l-3 3M5.6 18.4l3-3M18.4 18.4l-3-3" />
                </g>
                <g v-else>
                  <rect x="4" y="8" width="16" height="8" rx="2" />
                  <path d="M8 12h8M12 9.6v4.8" />
                </g>
              </svg>
            </span>
            <div class="device-hero__body">
              <div class="device-hero__title">
                <h2>{{ selectedLabel }}</h2>
                <span class="device-row__tag" :class="`device-row__tag--${selectedDevice.category}`">
                  {{ categoryText(selectedDevice.category) }}
                </span>
                <span
                  class="device-row__state"
                  :class="{ 'is-offline': !selectedDevice.online }"
                >
                  {{ selectedDevice.online ? '在线' : '离线' }}
                </span>
              </div>
              <p class="device-hero__sn">SN {{ selectedDevice.sn }}</p>
            </div>
            <div class="device-hero__live">
              <span>OSD 刷新</span>
              <strong>{{ formatTime(lastUpdated, false) }}</strong>
            </div>
          </div>

          <div class="device-meta-grid">
            <div>
              <span>设备名称</span>
              <strong>{{ selectedDevice.name }}</strong>
            </div>
            <div>
              <span>型号</span>
              <strong>{{ detailModelName }}</strong>
            </div>
            <div>
              <span>设备类别</span>
              <strong>{{ selectedDevice.deviceClass || '—' }}</strong>
            </div>
            <div>
              <span>固件版本</span>
              <strong>{{ detail?.detail?.firmwareVersion || '—' }}</strong>
            </div>
            <div>
              <span>添加时间</span>
              <strong>{{ formatAddTime(detail?.detail?.addTime ?? null) }}</strong>
            </div>
            <div>
              <span>父级 SN</span>
              <strong>{{ selectedDevice.parentSns.join(', ') || '—' }}</strong>
            </div>
          </div>

          <p v-if="detail?.detailError" class="device-detail-error">
            设备详情读取失败：{{ detail.detailError }}
          </p>

          <div v-if="subDevices.length" class="device-subdevices">
            <span class="device-subdevices__label">子设备</span>
            <span
              v-for="sub in subDevices"
              :key="sub.sn"
              class="device-subdevices__item"
              :class="{ 'is-offline': !sub.online }"
            >
              {{ sub.nickname || sub.sn }}
              <small>{{ sub.modelInfo?.name || sub.modelInfo?.key || sub.sn }}</small>
            </span>
          </div>
        </section>

        <div class="devices-panels">
          <section class="panel panel--snapshot">
            <div class="panel__head">
              <div>
                <h2>机场状态快照</h2>
                <p>{{ snapshot?.message || '来自 getDockDeviceStatus / getDroneDeviceStatus' }}</p>
              </div>
              <span class="panel__meta">
                {{ snapshot ? formatTime(snapshot.updatedTime) : '—' }}
              </span>
            </div>
            <div v-if="snapshot?.fields.length" class="kv-grid">
              <div v-for="field in snapshot.fields" :key="field.key" class="kv-item">
                <span>{{ field.label }}</span>
                <strong>{{ field.value }}</strong>
              </div>
            </div>
            <div v-else class="dashboard-empty dashboard-empty--compact">
              <strong>暂无状态快照</strong>
              <p>{{ snapshot?.message || '选择机场或飞机后自动读取。' }}</p>
            </div>
          </section>

          <section class="panel panel--osd">
            <div class="panel__head">
              <div>
                <h2>实时 OSD 遥测</h2>
                <p>{{ osd?.message || '等待 SDK 推送 OSD 数据' }}</p>
              </div>
              <span class="panel__meta">{{ osd?.fields.length ?? 0 }} 个字段</span>
            </div>
            <div v-if="osd?.fields.length" class="osd-grid">
              <article
                v-for="field in osd.fields"
                :key="field.key"
                class="osd-field"
                :class="`osd-field--${field.key}`"
              >
                <div class="osd-field__head">
                  <span>{{ field.label }}</span>
                  <small>{{ formatTime(field.updatedAt, false) }}</small>
                </div>
                <strong>{{ field.value }}</strong>
              </article>
            </div>
            <div v-else class="dashboard-empty dashboard-empty--compact">
              <strong>暂无 OSD 数据</strong>
              <p>{{ osd?.message || 'SDK 推送后会实时展示。' }}</p>
            </div>
          </section>
        </div>

        <div class="devices-panels">
          <section class="panel panel--changes">
            <div class="panel__head">
              <div>
                <h2>OSD 变更记录</h2>
                <p>字段值发生变化时记录，最新变更排在最前</p>
              </div>
              <span class="panel__meta">{{ osd?.changes.length ?? 0 }} 条</span>
            </div>
            <div v-if="osd?.changes.length" class="change-list">
              <article v-for="change in osd.changes" :key="change.id" class="change-row">
                <div class="change-row__head">
                  <strong>{{ change.label }}</strong>
                  <span>{{ formatTime(change.timestamp) }}</span>
                </div>
                <div class="change-row__values">
                  <span class="change-row__old">{{ change.oldValue }}</span>
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
                    <path d="M5 12h13M13 6l6 6-6 6" />
                  </svg>
                  <span class="change-row__new">{{ change.newValue }}</span>
                </div>
              </article>
            </div>
            <div v-else class="dashboard-empty dashboard-empty--compact">
              <strong>暂无 OSD 变更</strong>
              <p>OSD 字段值变化后会出现在这里。</p>
            </div>
          </section>

          <section class="panel panel--events">
            <div class="panel__head">
              <div>
                <h2>设备与拓扑事件</h2>
                <p>来自 listenWorkspaceDeviceChanged / listenDeviceTopoChanged / 在线状态</p>
              </div>
              <span class="panel__meta">{{ events.length }} 条</span>
            </div>
            <div v-if="events.length" class="event-list">
              <article
                v-for="event in events"
                :key="event.id"
                class="event-row"
                :class="{ 'is-selected': event.sn === selectedSn }"
              >
                <span class="event-row__tag" :class="`event-row__tag--${eventTone(event.type)}`">
                  {{ eventLabel(event.type) }}
                </span>
                <div class="event-row__body">
                  <strong>{{ event.title }}</strong>
                  <p>{{ event.detail }}</p>
                </div>
                <span class="event-row__time">{{ formatTime(event.timestamp) }}</span>
              </article>
            </div>
            <div v-else class="dashboard-empty dashboard-empty--compact">
              <strong>暂无事件</strong>
              <p>启停飞机或设备上下线后会实时记录。</p>
            </div>
          </section>
        </div>

        <footer class="dashboard-foot">
          <span>
            数据源：DJI FlightHub SDK ·
            {{ topology?.message || '等待连接本地底座' }}
          </span>
          <span>最近刷新 {{ formatTime(lastUpdated, false) }}</span>
        </footer>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import type { TaskLiveResponse, TaskTrackPoint } from '../api/tasks'

type ViewMode = 'drone' | 'wayline' | 'all'

const props = defineProps<{
  live: TaskLiveResponse | null
  trail?: TaskTrackPoint[]
  loading?: boolean
}>()

const container = ref<HTMLElement | null>(null)
const follow = ref(true)
const view = ref<ViewMode>('drone')

let map: L.Map | null = null
let plannedLayer: L.LayerGroup | null = null
let trackLayer: L.LayerGroup | null = null
let droneLayer: L.LayerGroup | null = null
let resizeObserver: ResizeObserver | null = null
let lastSignature = ''
let lastTaskKey = ''
let fitted = false

const planned = computed(() => props.live?.plannedWaypoints ?? [])
const serverTrack = computed(() => props.live?.track ?? [])
const trailPoints = computed(() => props.trail ?? [])
/**
 * 服务端飞行轨迹与前端按 OSD 位置累积的航迹合并：底座有真实轨迹时以它为主，
 * 没有时至少能看到飞机自进入页面以来的移动路径。
 */
const track = computed(() => {
  const merged = [...serverTrack.value, ...trailPoints.value]
  if (merged.length < 2) {
    return merged
  }
  merged.sort((a, b) => a.timestamp - b.timestamp)
  const out: TaskTrackPoint[] = []
  for (const point of merged) {
    const last = out[out.length - 1]
    if (
      last &&
      Math.abs(last.latitude - point.latitude) < 1e-6 &&
      Math.abs(last.longitude - point.longitude) < 1e-6
    ) {
      continue
    }
    out.push(point)
  }
  return out
})
const position = computed(() => {
  const value = props.live?.position
  if (!value?.available) {
    return null
  }
  return value
})
const percent = computed(() => props.live?.live?.percent ?? 0)
const waypointIndex = computed(() => props.live?.live?.waypointIndex ?? 0)
const totalWaypoints = computed(() => props.live?.live?.totalWaypoints ?? 0)
const source = computed(() => props.live?.live?.source ?? '')
const badgeLabel = computed(() => {
  if (!source.value) {
    return '进度'
  }
  if (source.value.startsWith('inflight')) {
    return '实时'
  }
  if (source.value.startsWith('estimate')) {
    return source.value === 'estimate-overrun' ? '估算·超时' : '估算'
  }
  return '进度'
})
const badgeTone = computed(() => {
  if (badgeLabel.value === '实时') {
    return 'is-live'
  }
  return badgeLabel.value.startsWith('估算') ? 'is-estimate' : ''
})
const hasData = computed(
  () => planned.value.length > 0 || track.value.length > 0 || position.value !== null,
)

function toRad(value: number): number {
  return (value * Math.PI) / 180
}

function distanceMeters(
  a: { latitude: number; longitude: number },
  b: { latitude: number; longitude: number },
): number {
  const radius = 6_371_000
  const dLat = toRad(b.latitude - a.latitude)
  const dLon = toRad(b.longitude - a.longitude)
  const h =
    Math.sin(dLat / 2) ** 2 +
    Math.cos(toRad(a.latitude)) * Math.cos(toRad(b.latitude)) * Math.sin(dLon / 2) ** 2
  return 2 * radius * Math.asin(Math.sqrt(h))
}

function formatDistance(meters: number): string {
  return meters >= 1000 ? `${(meters / 1000).toFixed(1)} km` : `${Math.round(meters)} m`
}

/** 飞机与最近规划航点的距离，用于提示两者是否相距过远。 */
const waylineDistance = computed(() => {
  const pos = position.value
  if (!pos || planned.value.length === 0) {
    return 0
  }
  return Math.min(...planned.value.map((point) => distanceMeters(pos, point)))
})

function droneIcon(heading: number | null | undefined): L.DivIcon {
  const rotate = typeof heading === 'number' ? `--heading:${heading}deg;` : ''
  return L.divIcon({
    className: 'task-map-marker-wrap',
    html: `<span class="task-map-drone"><span class="task-map-drone__pulse"></span><span class="task-map-drone__body" style="${rotate}"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3.4l1.6 5.1 5.8.9-4.2 3.9 1 5.7L12 16.4 7.8 19l1-5.7-4.2-3.9 5.8-.9L12 3.4Z"/></svg></span></span>`,
    iconSize: [40, 40],
    iconAnchor: [20, 20],
  })
}

function waypointIcon(index: number): L.DivIcon {
  return L.divIcon({
    className: 'task-map-marker-wrap',
    html: `<span class="task-map-waypoint">${index}</span>`,
    iconSize: [22, 22],
    iconAnchor: [11, 11],
  })
}

function signature(): string {
  const tail = track.value[track.value.length - 1]
  const pos = position.value
  return [
    props.live?.task?.uuid ?? '',
    planned.value.length,
    track.value.length,
    tail ? `${tail.latitude.toFixed(5)},${tail.longitude.toFixed(5)}` : '',
    pos ? `${pos.latitude.toFixed(5)},${pos.longitude.toFixed(5)},${pos.heading ?? ''}` : '',
    source.value,
    percent.value,
    waypointIndex.value,
  ].join('|')
}

function fitAll() {
  if (!map) {
    return
  }
  const bounds: L.LatLngExpression[] = []
  for (const point of planned.value) {
    bounds.push([point.latitude, point.longitude])
  }
  for (const point of track.value) {
    bounds.push([point.latitude, point.longitude])
  }
  const pos = position.value
  if (pos) {
    bounds.push([pos.latitude, pos.longitude])
  }
  if (bounds.length === 0) {
    return
  }
  if (bounds.length === 1) {
    map.setView(bounds[0], 17)
  } else {
    map.fitBounds(L.latLngBounds(bounds), { padding: [48, 48], maxZoom: 17 })
  }
  fitted = true
}

function render() {
  if (!map || !plannedLayer || !trackLayer || !droneLayer) {
    return
  }
  const taskKey = props.live?.task?.uuid ?? ''
  if (taskKey !== lastTaskKey) {
    lastTaskKey = taskKey
    fitted = false
    follow.value = true
    view.value = position.value ? 'drone' : 'all'
  }

  lastSignature = signature()
  plannedLayer.clearLayers()
  trackLayer.clearLayers()
  droneLayer.clearLayers()

  if (planned.value.length > 1) {
    L.polyline(
      planned.value.map((point) => [point.latitude, point.longitude] as L.LatLngTuple),
      {
        color: '#0891b2',
        weight: 3,
        opacity: 0.85,
        dashArray: '7 7',
        lineCap: 'round',
      },
    ).addTo(plannedLayer)
  }
  for (const point of planned.value) {
    L.marker([point.latitude, point.longitude], {
      icon: waypointIcon(point.index),
      keyboard: false,
      zIndexOffset: 400,
    })
      .bindTooltip(`规划航点 ${point.index}`, { direction: 'top', className: 'task-map-tooltip' })
      .addTo(plannedLayer)
  }

  if (track.value.length > 1) {
    L.polyline(
      track.value.map((point) => [point.latitude, point.longitude] as L.LatLngTuple),
      {
        color: '#10b981',
        weight: 4,
        opacity: 0.95,
        lineCap: 'round',
        lineJoin: 'round',
      },
    ).addTo(trackLayer)
  }

  const pos = position.value
  if (pos) {
    const marker = L.marker([pos.latitude, pos.longitude], {
      icon: droneIcon(pos.heading),
      zIndexOffset: 800,
      keyboard: false,
    })
    const parts = [`飞机 ${pos.latitude.toFixed(6)}, ${pos.longitude.toFixed(6)}`]
    if (typeof pos.height === 'number') {
      parts.push(`高度 ${Math.round(pos.height)} m`)
    }
    marker.bindTooltip(parts.join(' · '), {
      direction: 'top',
      offset: [0, -20],
      className: 'task-map-tooltip',
    })
    marker.addTo(droneLayer)
  }

  if (!fitted && hasData.value) {
    if (view.value === 'drone' && pos) {
      map.setView([pos.latitude, pos.longitude], 16)
      fitted = true
    } else {
      fitAll()
    }
    return
  }
  if (view.value === 'drone' && follow.value && pos) {
    map.panTo([pos.latitude, pos.longitude], { animate: true, duration: 0.4 })
  }
}

function focusDrone() {
  view.value = 'drone'
  follow.value = true
  const pos = position.value
  if (map && pos) {
    map.setView([pos.latitude, pos.longitude], Math.max(map.getZoom(), 16), { animate: true })
  } else {
    fitAll()
  }
}

function focusWayline() {
  view.value = 'wayline'
  follow.value = false
  if (!map || planned.value.length === 0) {
    return
  }
  if (planned.value.length === 1) {
    map.setView([planned.value[0].latitude, planned.value[0].longitude], 16, { animate: true })
    return
  }
  map.fitBounds(
    L.latLngBounds(
      planned.value.map((point) => [point.latitude, point.longitude] as L.LatLngTuple),
    ),
    { padding: [48, 48], maxZoom: 17 },
  )
}

function focusAll() {
  view.value = 'all'
  follow.value = false
  fitAll()
}

function initMap() {
  if (!container.value) {
    return
  }
  map = L.map(container.value, {
    zoomControl: false,
    minZoom: 3,
    maxZoom: 18,
    worldCopyJump: true,
  })
  map.setView([34.2, 108.9], 4)

  L.tileLayer(
    'https://webrd0{s}.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}',
    {
      subdomains: ['1', '2', '3', '4'],
      maxZoom: 18,
      attribution: '&copy; 高德地图',
    },
  ).addTo(map)

  L.control.zoom({ position: 'topright' }).addTo(map)
  L.control.scale({ imperial: false, position: 'bottomleft' }).addTo(map)

  plannedLayer = L.layerGroup().addTo(map)
  trackLayer = L.layerGroup().addTo(map)
  droneLayer = L.layerGroup().addTo(map)

  map.on('dragstart', () => {
    follow.value = false
  })

  resizeObserver = new ResizeObserver(() => map?.invalidateSize())
  resizeObserver.observe(container.value)
  window.setTimeout(() => map?.invalidateSize(), 0)
  render()
}

onMounted(initMap)

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = null
  plannedLayer = null
  trackLayer = null
  droneLayer = null
  map?.remove()
  map = null
})

watch(
  [() => props.live, () => props.trail],
  () => {
    if (signature() !== lastSignature) {
      render()
    }
  },
  { deep: true },
)
</script>

<template>
  <div class="task-map">
    <div ref="container" class="task-map__canvas"></div>

    <div class="task-map__top">
      <div class="task-map__hud">
        <span class="task-map__live" :class="badgeTone">
          {{ badgeLabel }}
        </span>
        <strong>{{ percent }}%</strong>
        <em>{{ totalWaypoints > 0 ? `${waypointIndex} / ${totalWaypoints} 航点` : '等待航点数据' }}</em>
      </div>

      <div class="task-map__views">
        <button
          v-if="position"
          type="button"
          :class="{ 'is-active': view === 'drone' }"
          @click="focusDrone"
        >
          飞机
        </button>
        <button
          v-if="planned.length > 0"
          type="button"
          :class="{ 'is-active': view === 'wayline' }"
          @click="focusWayline"
        >
          航线
        </button>
        <button
          v-if="hasData"
          type="button"
          :class="{ 'is-active': view === 'all' }"
          @click="focusAll"
        >
          全览
        </button>
      </div>
    </div>

    <button
      v-if="waylineDistance >= 1000 && view !== 'wayline'"
      type="button"
      class="task-map__hint"
      @click="focusWayline"
    >
      规划航线距飞机 {{ formatDistance(waylineDistance) }} · 点击查看
    </button>

    <div class="task-map__legend">
      <span><i class="task-map__legend-line is-plan"></i>规划航线</span>
      <span><i class="task-map__legend-line is-track"></i>已飞轨迹</span>
      <span><i class="task-map__legend-dot"></i>飞机</span>
    </div>

    <button
      v-if="position && view !== 'drone'"
      type="button"
      class="task-map__follow"
      @click="focusDrone"
    >
      回到飞机
    </button>

    <div v-if="loading && !props.live" class="task-map__empty">
      <span class="tasks-spinner"></span>
      <strong>正在加载任务地图…</strong>
    </div>
    <div v-else-if="!hasData" class="task-map__empty">
      <strong>暂无地图数据</strong>
      <p>任务执行后，这里会显示规划航线、已飞轨迹与飞机实时位置。</p>
    </div>
  </div>
</template>

<style scoped>
.task-map {
  position: relative;
  height: 260px;
  border-radius: 10px;
  overflow: hidden;
  border: 1px solid var(--border);
  background: #e8eef5;
  isolation: isolate;
}

.task-map__canvas {
  width: 100%;
  height: 100%;
  /* Leaflet 内部面板层级很高，限制在本地容器内，避免盖住任务页 sticky 面板 */
  z-index: 0;
}

.task-map__top {
  position: absolute;
  top: 10px;
  left: 10px;
  z-index: 500;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.task-map__hud {
  display: flex;
  align-items: baseline;
  gap: 7px;
  padding: 6px 10px;
  border-radius: 8px;
  background: rgba(15, 23, 42, 0.82);
  color: #fff;
  backdrop-filter: blur(6px);
  box-shadow: 0 6px 18px rgba(15, 23, 42, 0.25);
}

.task-map__hud strong {
  font-size: 15px;
}

.task-map__hud em {
  font-style: normal;
  font-size: 10px;
  color: rgba(226, 232, 240, 0.78);
}

.task-map__live {
  font-size: 9.5px;
  font-weight: 700;
  letter-spacing: 0.08em;
  padding: 2px 6px;
  border-radius: 999px;
  background: rgba(148, 163, 184, 0.3);
  color: #e2e8f0;
}

.task-map__live.is-live {
  background: #10b981;
  color: #042f1e;
}

.task-map__live.is-estimate {
  background: #f59e0b;
  color: #43260a;
}

.task-map__views {
  display: flex;
  gap: 2px;
  padding: 2px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.92);
  border: 1px solid var(--border);
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.08);
}

.task-map__views button {
  padding: 3px 9px;
  border: 0;
  border-radius: 5px;
  background: transparent;
  color: var(--muted);
  font-size: 10px;
  font-weight: 600;
  cursor: pointer;
}

.task-map__views button.is-active {
  background: var(--accent-soft, rgba(6, 182, 212, 0.14));
  color: var(--accent-strong);
}

.task-map__hint {
  position: absolute;
  left: 50%;
  bottom: 10px;
  z-index: 500;
  transform: translateX(-50%);
  max-width: calc(100% - 150px);
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid rgba(245, 158, 11, 0.45);
  background: rgba(255, 251, 235, 0.95);
  color: #b45309;
  font-size: 10px;
  font-weight: 600;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  cursor: pointer;
}

.task-map__legend {
  position: absolute;
  right: 10px;
  bottom: 10px;
  z-index: 500;
  display: flex;
  gap: 10px;
  padding: 5px 9px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.9);
  border: 1px solid var(--border);
  font-size: 9.5px;
  color: var(--muted);
}

.task-map__legend span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.task-map__legend-line {
  display: inline-block;
  width: 14px;
  height: 0;
  border-top: 2px dashed #0891b2;
}

.task-map__legend-line.is-track {
  border-top-style: solid;
  border-top-color: #10b981;
}

.task-map__legend-dot {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #0f172a;
  box-shadow: 0 0 0 2px rgba(15, 23, 42, 0.18);
}

.task-map__follow {
  position: absolute;
  right: 10px;
  bottom: 44px;
  z-index: 500;
  padding: 5px 10px;
  border-radius: 7px;
  border: 1px solid var(--border);
  background: #fff;
  color: var(--text);
  font-size: 10.5px;
  font-weight: 600;
  cursor: pointer;
}

.task-map__follow:hover {
  border-color: var(--accent);
  color: var(--accent-strong);
}

.task-map__empty {
  position: absolute;
  inset: 0;
  z-index: 400;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  padding: 20px;
  text-align: center;
  background: rgba(241, 245, 249, 0.86);
  color: var(--muted);
}

.task-map__empty strong {
  color: var(--text);
  font-size: 12px;
}

.task-map__empty p {
  margin: 0;
  max-width: 260px;
  font-size: 10.5px;
  line-height: 1.5;
}

:deep(.task-map-marker-wrap) {
  background: transparent;
  border: 0;
}

:deep(.task-map-waypoint) {
  display: grid;
  place-items: center;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: #fff;
  border: 2px solid #0891b2;
  color: #0e7490;
  font-size: 9.5px;
  font-weight: 700;
  box-shadow: 0 2px 6px rgba(8, 145, 178, 0.32);
}

:deep(.task-map-drone) {
  position: relative;
  display: grid;
  place-items: center;
  width: 40px;
  height: 40px;
}

:deep(.task-map-drone__pulse) {
  position: absolute;
  inset: 4px;
  border-radius: 50%;
  background: rgba(16, 185, 129, 0.22);
  animation: task-drone-pulse 2s ease-out infinite;
}

:deep(.task-map-drone__body) {
  position: relative;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: #0f172a;
  color: #67e8f9;
  border: 2px solid #fff;
  transform: rotate(var(--heading, 0deg));
  box-shadow: 0 4px 12px rgba(15, 23, 42, 0.4);
}

:deep(.task-map-drone__body svg) {
  width: 15px;
  height: 15px;
}

:deep(.task-map-tooltip) {
  font-size: 10px;
  border-radius: 6px;
}

@keyframes task-drone-pulse {
  0% {
    transform: scale(0.6);
    opacity: 0.9;
  }
  100% {
    transform: scale(1.6);
    opacity: 0;
  }
}

@media (prefers-reduced-motion: reduce) {
  :deep(.task-map-drone__pulse) {
    animation: none;
  }
}
</style>

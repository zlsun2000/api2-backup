<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import type { DashboardDevice } from '../api/dashboard'

const props = defineProps<{
  devices: DashboardDevice[]
}>()

const container = ref<HTMLElement | null>(null)
const locatedDevices = computed(() => props.devices.filter(hasLocation))

let map: L.Map | null = null
let markerLayer: L.LayerGroup | null = null
let resizeObserver: ResizeObserver | null = null
let lastLocatedCount = 0
let lastSignature = ''

function hasLocation(
  device: DashboardDevice,
): device is DashboardDevice & { latitude: number; longitude: number } {
  return typeof device.latitude === 'number' && typeof device.longitude === 'number'
}

function markerIcon(device: DashboardDevice, offsetIndex: number): L.DivIcon {
  const glyph =
    device.category === 'airport'
      ? '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="8.2"/><path d="M9 8.2v7.6M15 8.2v7.6M9 12h6"/></svg>'
      : '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><rect x="8" y="9" width="8" height="6" rx="2"/><path d="M5.2 5.2l3.4 3.4M18.8 5.2l-3.4 3.4M5.2 18.8l3.4-3.4M18.8 18.8l-3.4-3.4"/><circle cx="4.2" cy="4.2" r="1.8"/><circle cx="19.8" cy="4.2" r="1.8"/><circle cx="4.2" cy="19.8" r="1.8"/><circle cx="19.8" cy="19.8" r="1.8"/></svg>'
  const pulse = device.online ? '<span class="map-marker__pulse"></span>' : ''
  const shiftX = offsetIndex * 26
  const shiftY = offsetIndex * -26
  return L.divIcon({
    className: 'map-marker-wrapper',
    html: `<span class="map-marker map-marker--${device.category}${
      device.online ? '' : ' map-marker--offline'
    }" style="--marker-x:${shiftX}px;--marker-y:${shiftY}px">${pulse}${glyph}</span>`,
    iconSize: [38, 38],
    iconAnchor: [19, 19],
    popupAnchor: [0, -22],
  })
}

function popupContent(device: DashboardDevice): HTMLElement {
  const root = document.createElement('div')
  root.className = 'device-popup'

  const head = document.createElement('div')
  head.className = 'device-popup__head'
  const dot = document.createElement('span')
  dot.className = `device-popup__dot ${device.online ? 'is-online' : 'is-offline'}`
  const title = document.createElement('strong')
  title.textContent = device.name
  head.append(dot, title)
  root.append(head)

  const nickname = document.createElement('p')
  nickname.className = 'device-popup__name'
  nickname.textContent = `${device.category === 'airport' ? '机场' : '飞机'}${
    device.nickname ? ` · ${device.nickname}` : ''
  }`
  root.append(nickname)

  const sn = document.createElement('p')
  sn.className = 'device-popup__meta'
  sn.textContent = `SN ${device.sn}`
  root.append(sn)

  if (typeof device.latitude === 'number' && typeof device.longitude === 'number') {
    const coords = document.createElement('p')
    coords.className = 'device-popup__meta'
    coords.textContent = `${device.latitude.toFixed(6)}, ${device.longitude.toFixed(6)}`
    root.append(coords)
  }

  const status = document.createElement('p')
  status.className = 'device-popup__status'
  status.textContent = device.online ? '设备在线' : '设备离线'
  root.append(status)

  return root
}

function deviceSignature(): string {
  return props.devices
    .map(
      (device) =>
        `${device.sn}:${device.online}:${device.latitude ?? ''}:${device.longitude ?? ''}`,
    )
    .join('|')
}

function renderMarkers() {
  if (!map || !markerLayer) {
    return
  }
  lastSignature = deviceSignature()
  markerLayer.clearLayers()

  const placed = new Map<string, number>()
  const bounds: L.LatLngExpression[] = []

  for (const device of locatedDevices.value) {
    const key = `${device.latitude.toFixed(4)},${device.longitude.toFixed(4)}`
    const offsetIndex = placed.get(key) ?? 0
    placed.set(key, offsetIndex + 1)

    const marker = L.marker([device.latitude, device.longitude], {
      icon: markerIcon(device, offsetIndex),
      zIndexOffset: device.category === 'drone' ? 700 : 600,
      title: device.name,
    })
    marker.bindPopup(popupContent(device), { className: 'device-popup-shell' })
    marker.bindTooltip(`${device.name}${device.online ? '' : ' · 离线'}`, {
      direction: 'top',
      offset: [0, -22],
      className: 'device-tooltip',
    })
    marker.addTo(markerLayer)
    bounds.push([device.latitude, device.longitude])
  }

  if (bounds.length > 0 && bounds.length > lastLocatedCount) {
    if (bounds.length === 1) {
      map.setView(bounds[0], 17)
    } else {
      map.fitBounds(L.latLngBounds(bounds), { padding: [64, 64], maxZoom: 17 })
    }
  }
  lastLocatedCount = bounds.length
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
  markerLayer = L.layerGroup().addTo(map)

  resizeObserver = new ResizeObserver(() => map?.invalidateSize())
  resizeObserver.observe(container.value)
  window.setTimeout(() => map?.invalidateSize(), 0)
  renderMarkers()
}

onMounted(initMap)

onBeforeUnmount(() => {
  resizeObserver?.disconnect()
  resizeObserver = null
  markerLayer = null
  map?.remove()
  map = null
})

watch(
  () => props.devices,
  () => {
    if (deviceSignature() !== lastSignature) {
      renderMarkers()
    }
  },
  { deep: true },
)
</script>

<template>
  <div class="device-map-shell">
    <div ref="container" class="device-map"></div>

    <div v-if="locatedDevices.length === 0" class="device-map__empty">
      <span class="device-map__empty-icon" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6">
          <path d="M12 21s6-5.2 6-10a6 6 0 1 0-12 0c0 4.8 6 10 6 10Z" />
          <circle cx="12" cy="11" r="2.2" />
        </svg>
      </span>
      <strong>等待设备定位上报</strong>
      <p>连接本地 FlightHub SDK 后，机场与飞机的 OSD 位置会自动标注在这里。</p>
    </div>

    <div class="device-map__legend">
      <span><i class="legend-dot legend-dot--airport"></i>机场</span>
      <span><i class="legend-dot legend-dot--drone"></i>飞机</span>
      <span><i class="legend-dot legend-dot--offline"></i>离线</span>
    </div>
  </div>
</template>

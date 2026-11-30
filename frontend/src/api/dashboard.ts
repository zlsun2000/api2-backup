export interface DeviceStats {
  online: number
  offline: number
  total: number
}

export type DeviceCategory = 'airport' | 'drone'

export interface DashboardDevice {
  sn: string
  name: string
  nickname: string | null
  deviceClass: string
  category: DeviceCategory
  modelKey: string | null
  online: boolean
  parentSns: string[]
  latitude: number | null
  longitude: number | null
  height: number | null
  heading: number | null
  locationSource: string | null
  locationUpdatedAt: number | null
}

export interface DashboardOverview {
  generatedAt: string
  sdkConnected: boolean
  live: boolean
  status: 'LIVE' | 'CONNECTING' | 'DEGRADED' | 'DISABLED'
  message: string
  airports: DeviceStats
  aircraft: DeviceStats
  devices: DashboardDevice[]
}

function numberOrNull(value: unknown): number | null {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}

function normalizeDevice(raw: Partial<DashboardDevice>): DashboardDevice {
  return {
    sn: raw.sn ?? '',
    name: raw.name ?? '',
    nickname: raw.nickname ?? null,
    deviceClass: raw.deviceClass ?? '',
    category: raw.category === 'airport' ? 'airport' : 'drone',
    modelKey: raw.modelKey ?? null,
    online: Boolean(raw.online),
    parentSns: Array.isArray(raw.parentSns) ? raw.parentSns : [],
    latitude: numberOrNull(raw.latitude),
    longitude: numberOrNull(raw.longitude),
    height: numberOrNull(raw.height),
    heading: numberOrNull(raw.heading),
    locationSource: raw.locationSource ?? null,
    locationUpdatedAt: numberOrNull(raw.locationUpdatedAt),
  }
}

export async function fetchDashboardOverview(): Promise<DashboardOverview> {
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), 15_000)
  try {
    const response = await fetch('/api/dashboard/overview', {
      headers: { Accept: 'application/json' },
      cache: 'no-store',
      signal: controller.signal,
    })
    if (!response.ok) {
      throw new Error(`请求失败：${response.status}`)
    }
    const data = (await response.json()) as Partial<DashboardOverview>
    return {
      generatedAt: data.generatedAt ?? new Date().toISOString(),
      sdkConnected: Boolean(data.sdkConnected),
      live: Boolean(data.live),
      status: data.status ?? 'CONNECTING',
      message: data.message ?? '',
      airports: data.airports ?? { online: 0, offline: 0, total: 0 },
      aircraft: data.aircraft ?? { online: 0, offline: 0, total: 0 },
      devices: Array.isArray(data.devices) ? data.devices.map(normalizeDevice) : [],
    }
  } finally {
    window.clearTimeout(timer)
  }
}

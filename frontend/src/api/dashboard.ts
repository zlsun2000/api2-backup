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
    return (await response.json()) as DashboardOverview
  } finally {
    window.clearTimeout(timer)
  }
}

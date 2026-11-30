export type DeviceCategory = 'airport' | 'drone' | 'gateway' | 'other'

export interface SubscriptionInfo {
  deviceChangeListenId: number | null
  topoChangeListenId: number | null
  subscribed: boolean
  message: string
}

export interface TopologyNode {
  sn: string
  name: string
  nickname: string | null
  deviceClass: string
  category: DeviceCategory
  modelKey: string | null
  online: boolean
  parentSns: string[]
  children: TopologyNode[]
}

export interface DeviceSummary {
  sn: string
  name: string
  nickname: string | null
  deviceClass: string
  category: DeviceCategory
  modelKey: string | null
  online: boolean
  parentSns: string[]
}

export interface TopologyResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  subscriptions: SubscriptionInfo
  totalDevices: number
  roots: TopologyNode[]
  devices: DeviceSummary[]
}

export interface ModelView {
  key: string | null
  domain: string | null
  type: string | null
  subType: string | null
  name: string | null
  deviceClass: string | null
  developCode: string | null
}

export interface SubDeviceView {
  sn: string
  nickname: string | null
  modelInfo: ModelView | null
  online: boolean
  firmwareVersion: string | null
  firmwareStatus: number | null
  workingStatus: number | null
  flysafeDatabaseVersion: string | null
  parentSns: string[]
}

export interface DeviceDetail {
  nickname: string | null
  modelInfo: ModelView | null
  addTime: number | null
  firmwareVersion: string | null
  firmwareStatus: number | null
  workingStatus: number | null
  completeMachineSn: string | null
  subDevices: SubDeviceView[]
}

export interface DeviceDetailResponse {
  sn: string
  name: string
  nickname: string | null
  deviceClass: string
  category: DeviceCategory
  modelKey: string | null
  online: boolean
  parentSns: string[]
  detailError: string | null
  detail: DeviceDetail | null
}

export interface KeyValue {
  key: string
  label: string
  value: string
}

export interface SnapshotResponse {
  sn: string
  name: string
  category: DeviceCategory
  online: boolean
  updatedTime: number
  modelName: string | null
  modelKey: string | null
  generatedAt: number
  message: string
  fields: KeyValue[]
}

export interface OsdField {
  key: string
  label: string
  value: string
  updatedAt: number
}

export interface OsdChange {
  id: number
  sn: string
  field: string
  label: string
  oldValue: string
  newValue: string
  timestamp: number
}

export interface OsdResponse {
  sn: string
  name: string
  category: DeviceCategory
  online: boolean
  generatedAt: number
  message: string
  fields: OsdField[]
  changes: OsdChange[]
}

export interface DeviceEvent {
  id: number
  type: string
  sn: string | null
  title: string
  detail: string
  timestamp: number
}

export interface EventsResponse {
  generatedAt: number
  events: DeviceEvent[]
}

export interface RefreshResponse {
  refreshed: boolean
  generatedAt: string
  message: string
}

async function requestJson<T>(url: string, init?: RequestInit, timeout = 15_000): Promise<T> {
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), timeout)
  try {
    const response = await fetch(url, {
      ...init,
      headers: { Accept: 'application/json', ...(init?.headers ?? {}) },
      cache: 'no-store',
      signal: controller.signal,
    })
    if (!response.ok) {
      throw new Error(`请求失败：${response.status}`)
    }
    return (await response.json()) as T
  } finally {
    window.clearTimeout(timer)
  }
}

export function fetchDeviceTopology(refresh = false): Promise<TopologyResponse> {
  return requestJson<TopologyResponse>(
    `/api/devices/topology${refresh ? '?refresh=true' : ''}`,
    undefined,
    20_000,
  )
}

export function refreshDeviceTopology(): Promise<RefreshResponse> {
  return requestJson<RefreshResponse>('/api/devices/refresh', { method: 'POST' }, 20_000)
}

export function fetchDeviceDetail(sn: string): Promise<DeviceDetailResponse> {
  return requestJson<DeviceDetailResponse>(`/api/devices/${encodeURIComponent(sn)}`)
}

export function fetchDeviceSnapshot(sn: string): Promise<SnapshotResponse> {
  return requestJson<SnapshotResponse>(`/api/devices/${encodeURIComponent(sn)}/snapshot`)
}

export function fetchDeviceOsd(sn: string, limit = 60): Promise<OsdResponse> {
  return requestJson<OsdResponse>(
    `/api/devices/${encodeURIComponent(sn)}/osd?limit=${limit}`,
  )
}

export function fetchDeviceEvents(limit = 100, sn?: string): Promise<EventsResponse> {
  const query = new URLSearchParams({ limit: String(limit) })
  if (sn) {
    query.set('sn', sn)
  }
  return requestJson<EventsResponse>(`/api/devices/events?${query.toString()}`)
}

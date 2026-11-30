export interface WaylinePagination {
  page: number
  pageSize: number
  total: number
}

export interface WaylineSummary {
  id: string
  name: string
  types: number[]
  typeLabel: string
  size: number
  droneType: string | null
  payloadTypes: string[]
  updatedAt: number
  aiWayline: boolean
  withMegaphone: boolean
  withSearchLight: boolean
}

export interface WaylineListResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  pagination: WaylinePagination
  items: WaylineSummary[]
}

export interface WaylineStats {
  waylineType: number
  waylineTypeLabel: string
  pointCount: number
  droneType: string | null
  payloadTypes: string[]
  durationSeconds: number
  distanceMeters: number
  surveyAreaSquareMeters: number
  startLatitude: number
  startLongitude: number
  startAltitude: number
  aiWayline: boolean
  withMegaphone: boolean
  withSearchLight: boolean
}

export interface WaylineDetail {
  id: string
  name: string
  md5: string | null
  url: string | null
  suffix: string | null
  updatedAt: number
  stats: WaylineStats
  editorWarnings: Record<string, string>
  executeWarnings: Record<string, string>
}

export interface WaylineDetailResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  wayline: WaylineDetail
}

async function requestJson<T>(url: string, timeout = 25_000): Promise<T> {
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), timeout)
  try {
    const response = await fetch(url, {
      headers: { Accept: 'application/json' },
      cache: 'no-store',
      signal: controller.signal,
    })
    if (!response.ok) {
      let detail = `请求失败：${response.status}`
      try {
        const body = (await response.json()) as { error?: string; message?: string }
        detail = body.error || body.message || detail
      } catch {
        // 非 JSON 错误响应保留状态码
      }
      throw new Error(detail)
    }
    return (await response.json()) as T
  } finally {
    window.clearTimeout(timer)
  }
}

export function fetchWaylines(page = 1, pageSize = 50): Promise<WaylineListResponse> {
  const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize) })
  return requestJson<WaylineListResponse>(`/api/waylines?${params.toString()}`)
}

export function fetchWaylineDetail(waylineId: string): Promise<WaylineDetailResponse> {
  return requestJson<WaylineDetailResponse>(
    `/api/waylines/${encodeURIComponent(waylineId)}`,
  )
}

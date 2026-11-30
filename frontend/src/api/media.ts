export type MediaType = 'photo' | 'video' | 'other'

export interface MediaItem {
  fileId: number
  fileName: string
  suffix: string
  fileType: MediaType
  deviceSn: string
  flightId: string
  createdAt: string
  size: number
  sizeLabel: string
  objectKey: string
  filePath: string
  width?: number | null
  height?: number | null
  durationSeconds?: number | null
  payloadType?: string | null
}

export interface MediaListResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  deviceSn?: string | null
  fileType: string
  startIndex: number
  pageSize: number
  nextIndex: number
  total: number
  hasMore: boolean
  items: MediaItem[]
}

export interface MediaDeviceOption {
  sn: string
  name: string
  category: string
  deviceClass: string
  online: boolean
}

export interface MediaOverview {
  generatedAt: string
  sdkReady: boolean
  message: string
  devices: MediaDeviceOption[]
}

export interface MediaDownloadResponse {
  generatedAt: string
  fileId: number
  fileName: string
  url: string
}

export interface MediaDeleteResponse {
  generatedAt: string
  success: boolean
  deleted: number
  message: string
}

async function requestJson<T>(
  url: string,
  init: RequestInit = {},
  timeout = 60_000,
): Promise<T> {
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), timeout)
  try {
    const response = await fetch(url, {
      ...init,
      headers: {
        Accept: 'application/json',
        ...(init.body ? { 'Content-Type': 'application/json' } : {}),
        ...(init.headers ?? {}),
      },
      cache: 'no-store',
      signal: controller.signal,
    })
    if (!response.ok) {
      let detail = `请求失败：${response.status}`
      try {
        const body = (await response.json()) as { error?: string; message?: string }
        detail = body.message || body.error || detail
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

export function fetchMediaFiles(options: {
  deviceSn?: string
  fileType?: string
  startIndex?: number
  pageSize?: number
}): Promise<MediaListResponse> {
  const params = new URLSearchParams({
    fileType: options.fileType || 'all',
    startIndex: String(options.startIndex ?? 0),
    pageSize: String(options.pageSize ?? 12),
  })
  if (options.deviceSn) {
    params.set('deviceSn', options.deviceSn)
  }
  return requestJson<MediaListResponse>(`/api/media?${params.toString()}`)
}

export function fetchMediaDevices(): Promise<MediaOverview> {
  return requestJson<MediaOverview>('/api/media/devices')
}

export function fetchMediaDownloadUrl(fileId: number): Promise<MediaDownloadResponse> {
  return requestJson<MediaDownloadResponse>(
    `/api/media/${encodeURIComponent(String(fileId))}/download`,
  )
}

export function deleteMediaFiles(fileIds: number[]): Promise<MediaDeleteResponse> {
  return requestJson<MediaDeleteResponse>('/api/media/delete', {
    method: 'POST',
    body: JSON.stringify({ fileIds }),
  })
}

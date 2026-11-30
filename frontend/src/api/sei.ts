export interface SeiSessionStatus {
  active: boolean
  liveStarted: boolean
  message: string
  error: string | null
  droneSn: string | null
  dockSn: string | null
  payloadIndex: string | null
  availablePayloads: string[]
  rangeListenId: number
  arListenId: number
  fovListenId: number
  liveStreamListenId: number
  seiCount: number
  fovCount: number
  osdCount: number
  lastSeiAt: number
  lastOsdAt: number
  startedAt: number
  hFovDeg: number | null
  vFovDeg: number | null
  focalLengthMm: number | null
  seiNonZero: boolean
  /** 原始码流帧计数，用于诊断 SEI 是否随码流下发（可选，兼容旧后端） */
  frameCount?: number
  /** 码流中检测到的 SEI NAL 数量 */
  seiNalCount?: number
  /** 首个 SEI NAL 的十六进制前缀 */
  seiNalPreview?: string | null
  lastFrameAt?: number
  /** 当前会话由内置录制航线模拟 SEI / OSD（模拟器码流不含 SEI 时用于演示） */
  demo?: boolean
  /** 录制航线当前轮播放进度 0–1 */
  demoProgress?: number
  /** 录制航线已循环轮次 */
  demoLoop?: number
}

export interface SeiStartResponse {
  generatedAt: string
  success: boolean
  message: string
  session: SeiSessionStatus
}

export interface SeiStatusResponse {
  generatedAt: string
  session: SeiSessionStatus
}

export interface StartSeiPayload {
  droneSn?: string
  dockSn?: string
  payloadIndex?: string
  /** true：使用后端内置录制航线模拟 SEI / OSD，不依赖模拟器码流 */
  demo?: boolean
}

export interface SeiTelemetry {
  /** true 表示本条为演示回放数据（录制航线） */
  demo?: boolean
  cameraYaw?: number
  cameraPitch?: number
  cameraRoll?: number
  cameraPosX?: number
  cameraPosY?: number
  cameraPosZ?: number
  latitude?: number
  longitude?: number
  gndOriginZ?: number
  altitude?: number
  decodedSeiLatitude?: number
  decodedSeiLongitude?: number
  fovHorizontal?: number
  fovVertical?: number
  curActualFocalLength?: number
  focalLengthMm?: number
  poseYaw?: number
  posePitch?: number
  poseRoll?: number
  poseSource?: 'sei' | 'osd' | 'demo'
  hFovDeg?: number
  vFovDeg?: number
  fovSource?: 'sei' | 'osd-zoom' | 'default' | 'demo'
  zoomFactor?: number
  originLat?: number
  originLng?: number
  originHeight?: number
  originSource?: string
  cameraLat?: number
  cameraLng?: number
  cameraHeight?: number
  positionSource?: string
  aircraftLat?: number
  aircraftLng?: number
  aircraftHeight?: number
  aircraftElevation?: number
  aircraftHeading?: number
  aircraftPitch?: number
  aircraftRoll?: number
  gimbalPayloadIndex?: string
  gimbalYaw?: number
  gimbalPitch?: number
  gimbalRoll?: number
  /** 演示回放：与当前 SEI 对应的卫星画面帧号（逐帧录制） */
  demoFrameIndex?: number
  /** 演示回放：卫星画面帧地址（真实卫星瓦片按相机位姿重采样成像） */
  demoFrameUrl?: string
  demoFrameWidth?: number
  demoFrameHeight?: number
  seiUpdatedAt?: number
  fovUpdatedAt?: number
  osdUpdatedAt?: number
}

export interface OsdTelemetry {
  demo?: boolean
  location?: {
    latitude: number
    longitude: number
    height: number
    elevation: number
  }
  attitude?: {
    heading: number
    pitch: number
    roll: number
  }
  gimbal?: {
    payloadIndex: string
    yaw: number
    pitch: number
    roll: number
  }
  mode?: {
    name: string
    value: number
  }
  battery?: {
    capacityPercent: number
    remainFlightTime: number
    returnHomePower: number
    landingPower: number
  }
  speed?: {
    horizontal: number
    vertical: number
  }
  dock?: {
    latitude: number
    longitude: number
    height: number
    heading: number
  }
  zoomFactor?: number
  updatedAt: number
}

export type SeiSocketMessage =
  | {
      type: 'sei'
      sentAt: number
      intervalMs: number
      /** true 表示码流中没有 SEI，本条位姿/FOV 由 OSD 推算 */
      fallback?: boolean
      /** true 表示本条由内置录制航线模拟 */
      demo?: boolean
      data: SeiTelemetry
    }
  | {
      type: 'osd'
      sentAt: number
      intervalMs: number
      demo?: boolean
      data: OsdTelemetry
      session: SeiSessionStatus
    }
  | { type: 'status'; sentAt: number; session: SeiSessionStatus }

async function requestJson<T>(url: string, init: RequestInit = {}, timeout = 30_000): Promise<T> {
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

export function startSei(payload: StartSeiPayload = {}): Promise<SeiStartResponse> {
  return requestJson<SeiStartResponse>(
    '/api/sei/start',
    { method: 'POST', body: JSON.stringify(payload) },
    60_000,
  )
}

export function stopSei(): Promise<{ session: SeiSessionStatus }> {
  return requestJson<{ session: SeiSessionStatus }>('/api/sei/stop', { method: 'POST' })
}

export function fetchSeiStatus(): Promise<SeiStatusResponse> {
  return requestJson<SeiStatusResponse>('/api/sei/status')
}

/** /ws/sei 的浏览器地址：页面为 HTTPS 时自动使用 wss。 */
export function seiSocketUrl(): string {
  const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  return `${protocol}//${window.location.host}/ws/sei`
}

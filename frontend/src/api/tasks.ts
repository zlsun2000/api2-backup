export interface TaskPagination {
  page: number
  pageSize: number
  total: number
}

export interface TaskView {
  uuid: string
  name: string
  taskType: number
  taskTypeLabel: string
  status: number
  statusLabel: string
  deviceSn: string
  dockSn: string
  waylineId: string
  beginAt: string | null
  endAt: string | null
  runAt: string | null
  completedAt: string | null
  createdAt: string | null
  updatedAt: string | null
  currentWaypointIndex: number
  totalWaypoints: number
  progress: number
  waylineDuration: number
  rthMode: number
  rthAltitude: number
  minBatteryCapacity: number
  breakPointResume: boolean
  recordAvailable: boolean
  liveProgress: boolean
  progressSource: string | null
  liveUpdatedAt: string | null
}

export interface TaskListResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  pagination: TaskPagination
  items: TaskView[]
}

export interface TaskDetailResponse {
  generatedAt: string
  sdkReady: boolean
  message: string
  task: TaskView
}

export interface TaskActionResponse {
  generatedAt: string
  success: boolean
  message: string
  task: TaskView | null
}

export interface TaskEventView {
  eventId: string
  action: string
  taskId: string
  deviceSn: string
  status: number
  statusLabel: string
  timestamp: number
}

export interface TaskEventsResponse {
  generatedAt: string
  taskId: string
  events: TaskEventView[]
}

export interface TaskLiveProgress {
  live: boolean
  source: string
  percent: number
  waypointIndex: number
  totalWaypoints: number
  status: number
  statusLabel: string
  waylineDuration: number
  inFlightWaylineId: string | null
  taskName: string | null
  updatedAt: string | null
}

export interface TaskLivePosition {
  available: boolean
  latitude: number
  longitude: number
  height: number | null
  heading: number | null
  source: string | null
  updatedAt: string | null
}

export interface TaskTrackPoint {
  timestamp: number
  latitude: number
  longitude: number
  height: number
}

export interface TaskWaylinePoint {
  index: number
  latitude: number
  longitude: number
  height: number
}

export interface TaskLiveResponse {
  generatedAt: string
  taskId: string
  sdkReady: boolean
  message: string
  task: TaskView
  live: TaskLiveProgress
  position: TaskLivePosition
  track: TaskTrackPoint[]
  plannedWaypoints: TaskWaylinePoint[]
}

export interface CreateTaskPayload {
  name?: string
  waylineId: string
  dockSn?: string
  droneSn?: string
  taskType?: number
  rthAltitude?: number
  outOfControlAction?: number
  minBatteryCapacity?: number
}

async function requestJson<T>(
  url: string,
  init: RequestInit = {},
  timeout = 30_000,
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
        const body = (await response.json()) as {
          error?: string
          message?: string
        }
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

export function fetchTasks(
  page = 1,
  pageSize = 20,
  statuses: number[] = [],
): Promise<TaskListResponse> {
  const params = new URLSearchParams({
    page: String(page),
    pageSize: String(pageSize),
  })
  for (const status of statuses) {
    params.append('status', String(status))
  }
  return requestJson<TaskListResponse>(`/api/tasks?${params.toString()}`)
}

export function fetchTaskDetail(taskId: string): Promise<TaskDetailResponse> {
  return requestJson<TaskDetailResponse>(`/api/tasks/${encodeURIComponent(taskId)}`)
}

export function fetchTaskLive(taskId: string): Promise<TaskLiveResponse> {
  return requestJson<TaskLiveResponse>(
    `/api/tasks/${encodeURIComponent(taskId)}/live`,
    {},
    60_000,
  )
}

export function fetchTaskEvents(taskId: string): Promise<TaskEventsResponse> {
  return requestJson<TaskEventsResponse>(
    `/api/tasks/${encodeURIComponent(taskId)}/events`,
  )
}

export function createTask(payload: CreateTaskPayload): Promise<TaskActionResponse> {
  return requestJson<TaskActionResponse>('/api/tasks', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function pauseTask(taskId: string): Promise<TaskActionResponse> {
  return requestJson<TaskActionResponse>(
    `/api/tasks/${encodeURIComponent(taskId)}/pause`,
    { method: 'POST' },
    45_000,
  )
}

export function resumeTask(taskId: string): Promise<TaskActionResponse> {
  return requestJson<TaskActionResponse>(
    `/api/tasks/${encodeURIComponent(taskId)}/resume`,
    { method: 'POST' },
    45_000,
  )
}

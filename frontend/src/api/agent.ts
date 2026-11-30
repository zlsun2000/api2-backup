export type PlanStatus =
  | 'PENDING_CONFIRM'
  | 'INVALID'
  | 'RUNNING'
  | 'SUCCESS'
  | 'FAILED'
  | 'CANCELED'

export type StepStatus =
  | 'PENDING'
  | 'WAITING_CONFIRM'
  | 'RUNNING'
  | 'SUCCESS'
  | 'FAILED'
  | 'CANCELED'

export type RiskLevel = 'LOW' | 'MEDIUM' | 'HIGH'

export interface AgentStepView {
  id: string
  tool: string
  arguments: Record<string, unknown>
  risk: RiskLevel
  dependsOn: string[]
  reason?: string | null
  status: StepStatus
  requiresConfirm: boolean
  approved: boolean
  result?: string | null
  error?: string | null
  startedAt?: string | null
  finishedAt?: string | null
}

export interface AgentPlanView {
  planId: string
  conversationId: string
  userMessage: string
  assistantText: string
  summary?: string | null
  status: PlanStatus
  error?: string | null
  /** 执行结束后的自然语言汇报（成功/失败/取消）；未结束时为空 */
  report?: string | null
  createdAt: string
  confirmedAt?: string | null
  steps: AgentStepView[]
}

export interface AgentChatResponse {
  generatedAt: string
  conversationId: string
  assistantText: string
  plan: AgentPlanView
  validationErrors?: string[]
  llmModel?: string
}

export interface AgentActionResponse {
  generatedAt: string
  success: boolean
  message: string
  plan: AgentPlanView
}

export interface AgentEvent {
  type: string
  planId: string
  stepId?: string | null
  status: PlanStatus
  message: string
  plan: AgentPlanView
  at: string
}

export interface AgentToolSummary {
  name: string
  description?: string | null
  risk: RiskLevel
  actions: string[]
  schema: Record<string, unknown>
}

export interface AgentToolsResponse {
  generatedAt: string
  total: number
  tools: AgentToolSummary[]
}

async function requestJson<T>(
  url: string,
  init: RequestInit = {},
  timeout = 120_000,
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

export function agentChat(
  message: string,
  conversationId?: string,
): Promise<AgentChatResponse> {
  return requestJson<AgentChatResponse>('/api/agent/chat', {
    method: 'POST',
    body: JSON.stringify({ message, conversationId }),
  })
}

export function fetchAgentPlan(planId: string): Promise<AgentPlanView> {
  return requestJson<AgentPlanView>(`/api/agent/plans/${encodeURIComponent(planId)}`)
}

export function confirmAgentPlan(planId: string): Promise<AgentActionResponse> {
  return requestJson<AgentActionResponse>(
    `/api/agent/plans/${encodeURIComponent(planId)}/confirm`,
    { method: 'POST' },
  )
}

export function confirmAgentStep(
  planId: string,
  stepId: string,
): Promise<AgentActionResponse> {
  return requestJson<AgentActionResponse>(
    `/api/agent/plans/${encodeURIComponent(planId)}/steps/${encodeURIComponent(stepId)}/confirm`,
    { method: 'POST' },
  )
}

export function cancelAgentPlan(planId: string): Promise<AgentActionResponse> {
  return requestJson<AgentActionResponse>(
    `/api/agent/plans/${encodeURIComponent(planId)}/cancel`,
    { method: 'POST' },
  )
}

export function fetchAgentTools(): Promise<AgentToolsResponse> {
  return requestJson<AgentToolsResponse>('/api/agent/tools')
}

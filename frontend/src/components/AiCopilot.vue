<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, reactive, ref } from 'vue'
import {
  agentChat,
  cancelAgentPlan,
  confirmAgentPlan,
  confirmAgentStep,
  fetchAgentPlan,
  fetchAgentTools,
  type AgentEvent,
  type AgentPlanView,
  type AgentStepView,
  type PlanStatus,
  type RiskLevel,
} from '../api/agent'

type ChatRole = 'user' | 'assistant' | 'system'

interface ChatMessage {
  id: string
  role: ChatRole
  text: string
  planId?: string
  at: number
}

const EXAMPLES = [
  '列出当前工作空间的设备',
  '查询机场的实时状态',
  '列出媒体库中的照片',
  '查询最近的飞行任务',
]

const PLAN_LABELS: Record<PlanStatus, string> = {
  PENDING_CONFIRM: '待确认',
  INVALID: '计划无效',
  RUNNING: '执行中',
  SUCCESS: '执行成功',
  FAILED: '执行失败',
  CANCELED: '已取消',
}

const STEP_LABELS: Record<string, string> = {
  PENDING: '等待',
  WAITING_CONFIRM: '待单独确认',
  RUNNING: '执行中',
  SUCCESS: '成功',
  FAILED: '失败',
  CANCELED: '未执行',
}

const RISK_LABELS: Record<RiskLevel, string> = {
  LOW: '低风险',
  MEDIUM: '中风险',
  HIGH: '高风险',
}

const isOpen = ref(false)
const messages = ref<ChatMessage[]>([])
const plans = reactive<Record<string, AgentPlanView>>({})
const planLogs = reactive<Record<string, string[]>>({})
const input = ref('')
const sending = ref(false)
const errorText = ref('')
const socketState = ref<'connecting' | 'open' | 'closed'>('closed')
const toolCount = ref(0)
const busyPlanId = ref('')
const busyStepId = ref('')

const messagesEl = ref<HTMLElement | null>(null)
let conversationId: string | undefined
let socket: WebSocket | null = null
let reconnectTimer: number | null = null
let toolCountLoaded = false
let messageSeq = 0
let disposed = false
/** 已经向用户汇报过结果的计划，避免 WebSocket 与轮询重复播报 */
const reportedPlans = new Set<string>()
/** 计划执行中的兜底轮询定时器（WebSocket 断线时仍能拿到最终结果与汇报） */
const pollTimers = new Map<string, number>()
const activePolls = new Set<string>()

const canSend = computed(() => input.value.trim().length > 0 && !sending.value)
const socketLabel = computed(() => {
  if (socketState.value === 'open') return '实时进度已连接'
  if (socketState.value === 'connecting') return '正在连接进度通道'
  return '进度通道未连接'
})

function planStatusClass(status?: PlanStatus): string {
  if (!status) return ''
  return `is-${status.toLowerCase()}`
}

function stepStatusClass(status: string): string {
  return `is-${status.toLowerCase()}`
}

function riskClass(risk: RiskLevel): string {
  return `risk-${risk.toLowerCase()}`
}

function newMessage(role: ChatRole, text: string, planId?: string): ChatMessage {
  messageSeq += 1
  return {
    id: `${Date.now()}-${messageSeq}`,
    role,
    text,
    planId,
    at: Date.now(),
  }
}

function appendMessage(message: ChatMessage) {
  messages.value.push(message)
  scrollToBottom()
}

function scrollToBottom() {
  void nextTick(() => {
    const el = messagesEl.value
    if (el) {
      el.scrollTop = el.scrollHeight
    }
  })
}

function pushLog(planId: string, text: string) {
  const logs = planLogs[planId] ?? []
  logs.push(`${new Date().toLocaleTimeString()} · ${text}`)
  planLogs[planId] = logs.slice(-8)
}

function progressScore(plan: AgentPlanView): number {
  const settled = (plan.steps ?? []).filter((step) =>
    ['SUCCESS', 'FAILED', 'CANCELED'].includes(step.status),
  ).length
  const terminal = ['SUCCESS', 'FAILED', 'CANCELED', 'INVALID'].includes(plan.status)
  return settled + (terminal ? 100 : 0)
}

function isTerminalPlan(plan: AgentPlanView): boolean {
  return plan.status === 'SUCCESS' || plan.status === 'FAILED' || plan.status === 'CANCELED'
}

function truncateLine(text: string, max: number): string {
  const line = text.replace(/\s+/g, ' ').trim()
  return line.length <= max ? line : `${line.slice(0, max)}…`
}

/** 后端未返回 report（例如旧数据或轮询兜底）时，在前端按步骤拼一份结构化汇报。 */
function buildLocalReport(plan: AgentPlanView): string {
  const steps = plan.steps ?? []
  const success = steps.filter((step) => step.status === 'SUCCESS').length
  const lines: string[] = []
  if (plan.status === 'SUCCESS') {
    lines.push(`任务执行完成：共 ${steps.length} 步，全部成功。`)
  } else if (plan.status === 'FAILED') {
    lines.push(`任务执行失败：共 ${steps.length} 步，成功 ${success} 步。`)
  } else if (plan.status === 'CANCELED') {
    lines.push('任务已取消，未执行完的步骤已跳过。')
  } else {
    lines.push(`执行结束：${plan.status}`)
  }
  if (plan.error) {
    lines.push(`原因：${plan.error}`)
  }
  steps.forEach((step, index) => {
    let line = `${index + 1}. ${step.tool}：${STEP_LABELS[step.status] || step.status}`
    const source = step.status === 'FAILED' ? step.error || '' : step.result || ''
    const snippet = truncateLine(source, 160)
    if (snippet) {
      line += `，${step.status === 'FAILED' ? '原因' : '结果摘要'}：${snippet}`
    }
    lines.push(line)
  })
  return lines.join('\n')
}

/** 计划进入终态后，在对话里补一条 AI 汇报（每份计划只播报一次）。 */
function reportTerminalPlan(
  plan: AgentPlanView,
  eventMessage?: string,
  sourceType?: string,
) {
  if (!isTerminalPlan(plan)) return
  if ((plan.steps?.length ?? 0) === 0) return
  if (reportedPlans.has(plan.planId)) return
  // 后端在生成汇报前会先广播一条终态事件：失败时是 fail() 的 "step" 事件（只有错误短句），
  // 真正的 AI 汇报随后由 "done" 事件带 report 送达。这里必须等到 report 或非 step 事件，
  // 否则短错误会在详细汇报到达前抢先播报，并让 reportedPlans 把后面的汇报压掉。
  // 轮询拿到的无 report 终态同理先等汇报。
  if (!plan.report?.trim() && (!eventMessage || sourceType === 'step')) return
  reportedPlans.add(plan.planId)
  stopPolling(plan.planId)
  const report = plan.report?.trim()
  const generic = !eventMessage || eventMessage.startsWith('执行结束：')
  const text =
    report ||
    (generic || plan.status === 'CANCELED'
      ? buildLocalReport(plan)
      : eventMessage || buildLocalReport(plan))
  appendMessage(newMessage('assistant', text))
}

function stopPolling(planId: string) {
  const timer = pollTimers.get(planId)
  if (timer !== undefined) {
    window.clearTimeout(timer)
    pollTimers.delete(planId)
  }
  activePolls.delete(planId)
}

/** WebSocket 不可靠或漏事件时，计划执行期间用 HTTP 轮询兜底，确保终态与汇报一定送达。 */
function startPolling(planId: string) {
  if (activePolls.has(planId)) return
  activePolls.add(planId)
  let attempts = 0
  const tick = async () => {
    pollTimers.delete(planId)
    if (disposed) {
      activePolls.delete(planId)
      return
    }
    attempts += 1
    try {
      const latest = await fetchAgentPlan(planId)
      applyPlan(latest)
      if (isTerminalPlan(latest)) {
        // 终态但汇报还没生成完：继续轮询几次，等 report 落库后再展示
        if (latest.report?.trim() || attempts >= 5) {
          activePolls.delete(planId)
          return
        }
      }
    } catch {
      // 瞬时失败继续轮询
    }
    if (!disposed && attempts < 300) {
      pollTimers.set(planId, window.setTimeout(tick, 2000))
    } else {
      activePolls.delete(planId)
    }
  }
  pollTimers.set(planId, window.setTimeout(tick, 1500))
}

function applyPlan(plan: AgentPlanView, eventMessage?: string, sourceType?: string) {
  const current = plans[plan.planId]
  if (current && progressScore(current) > progressScore(plan)) {
    if (eventMessage) {
      pushLog(plan.planId, eventMessage)
    }
    return
  }
  plans[plan.planId] = plan
  if (eventMessage) {
    pushLog(plan.planId, eventMessage)
  }
  if (plan.status === 'RUNNING') {
    startPolling(plan.planId)
  }
  reportTerminalPlan(plan, eventMessage, sourceType)
}

function openPanel() {
  isOpen.value = true
  if (!toolCountLoaded) {
    toolCountLoaded = true
    fetchAgentTools()
      .then((response) => {
        toolCount.value = response.total
      })
      .catch(() => {
        toolCount.value = 0
      })
  }
  if (!socket || socket.readyState === WebSocket.CLOSED) {
    connectSocket()
  }
}

function closePanel() {
  isOpen.value = false
}

function togglePanel() {
  if (isOpen.value) {
    closePanel()
  } else {
    openPanel()
  }
}

function useExample(text: string) {
  input.value = text
}

async function send() {
  const message = input.value.trim()
  if (!message || sending.value) {
    return
  }
  input.value = ''
  errorText.value = ''
  appendMessage(newMessage('user', message))
  sending.value = true
  try {
    const response = await agentChat(message, conversationId)
    conversationId = response.conversationId
    const assistant = newMessage('assistant', response.assistantText, response.plan.planId)
    appendMessage(assistant)
    const planNotice =
      response.plan.status === 'PENDING_CONFIRM'
        ? '计划已生成，等待人工确认'
        : response.plan.status === 'INVALID'
          ? '计划未通过校验，已拒绝执行'
          : '已完成规划，无需调用工具'
    applyPlan(response.plan, planNotice)
    if (response.validationErrors && response.validationErrors.length > 0) {
      pushLog(response.plan.planId, `校验提示：${response.validationErrors.join('；')}`)
    }
  } catch (error) {
    const text = error instanceof Error ? error.message : String(error)
    errorText.value = text
    appendMessage(newMessage('system', `规划失败：${text}`))
  } finally {
    sending.value = false
  }
}

async function onConfirmPlan(planId: string) {
  if (busyPlanId.value) return
  busyPlanId.value = planId
  errorText.value = ''
  try {
    const response = await confirmAgentPlan(planId)
    applyPlan(response.plan, '已人工确认，开始按依赖顺序执行')
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  } finally {
    busyPlanId.value = ''
  }
}

async function onCancelPlan(planId: string) {
  if (busyPlanId.value) return
  busyPlanId.value = planId
  errorText.value = ''
  try {
    const response = await cancelAgentPlan(planId)
    applyPlan(response.plan, '计划已取消')
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  } finally {
    busyPlanId.value = ''
  }
}

async function onConfirmStep(planId: string, stepId: string) {
  if (busyStepId.value) return
  busyStepId.value = stepId
  errorText.value = ''
  try {
    const response = await confirmAgentStep(planId, stepId)
    applyPlan(response.plan, `高风险步骤 ${stepId} 已单独确认`)
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  } finally {
    busyStepId.value = ''
  }
}

function stepArgs(step: AgentStepView): string {
  try {
    return JSON.stringify(step.arguments ?? {}, null, 2)
  } catch {
    return '{}'
  }
}

function planProgress(plan: AgentPlanView): string {
  const steps = plan.steps ?? []
  const done = steps.filter((step) => step.status === 'SUCCESS').length
  return `${done}/${steps.length} 步完成`
}

function connectSocket() {
  if (disposed) return
  if (socket && (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)) {
    return
  }
  const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:'
  socketState.value = 'connecting'
  const ws = new WebSocket(`${protocol}//${window.location.host}/ws/agent`)
  socket = ws
  ws.onopen = () => {
    socketState.value = 'open'
  }
  ws.onmessage = (event) => {
    try {
      const payload = JSON.parse(String(event.data)) as AgentEvent
      if (!payload?.plan?.planId) return
      applyPlan(payload.plan, payload.message, payload.type)
    } catch {
      // 忽略非 Agent 事件
    }
  }
  ws.onclose = () => {
    socketState.value = 'closed'
    socket = null
    if (!disposed && isOpen.value) {
      if (reconnectTimer !== null) window.clearTimeout(reconnectTimer)
      reconnectTimer = window.setTimeout(() => {
        reconnectTimer = null
        connectSocket()
      }, 3000)
    }
  }
  ws.onerror = () => {
    socketState.value = 'closed'
  }
}

onMounted(() => {
  connectSocket()
})

onUnmounted(() => {
  disposed = true
  if (reconnectTimer !== null) {
    window.clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  for (const timer of pollTimers.values()) {
    window.clearTimeout(timer)
  }
  pollTimers.clear()
  activePolls.clear()
  if (socket) {
    socket.close()
    socket = null
  }
})
</script>

<template>
  <div class="ai-copilot">
    <Transition name="copilot-panel">
      <section v-if="isOpen" class="agent-panel" aria-label="AI 飞行助手">
        <header class="agent-panel__head">
          <span class="agent-panel__icon" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"
              stroke-linecap="round" stroke-linejoin="round">
              <path d="M12 3.5 13.6 9l5.4 1.6-5.4 1.7L12 17.8l-1.6-5.5L5 10.6 10.4 9 12 3.5Z" />
              <path d="M18.5 16.5l.7 2.3 2.3.7-2.3.7-.7 2.3-.7-2.3-2.3-.7 2.3-.7.7-2.3Z" />
            </svg>
          </span>
          <div class="agent-panel__title">
            <h2>AI 飞行助手</h2>
            <p>
              dji-cloud-api MCP · {{ toolCount > 0 ? `${toolCount} 个白名单工具` : 'MCP 工具' }}
              · {{ socketLabel }}
            </p>
          </div>
          <span class="agent-panel__dot" :class="{ 'is-live': socketState === 'open' }"></span>
          <button type="button" class="agent-panel__close" aria-label="关闭 AI 飞行助手"
            @click="closePanel">×</button>
        </header>

        <div ref="messagesEl" class="agent-chat">
          <div v-if="messages.length === 0" class="agent-chat__empty">
            <p>用自然语言描述需求，我会先生成一份结构化执行计划。</p>
            <p class="agent-chat__empty-note">
              未经你确认，不会调用任何写操作；高风险步骤还需逐项确认。
            </p>
            <div class="agent-chat__examples">
              <button v-for="example in EXAMPLES" :key="example" type="button"
                @click="useExample(example)">{{ example }}</button>
            </div>
          </div>

          <template v-for="message in messages" :key="message.id">
            <div class="agent-msg" :class="`is-${message.role}`">
              <span class="agent-msg__role">{{ message.role === 'user' ? '你' : message.role === 'assistant' ? 'AI' : '系统' }}</span>
              <p class="agent-msg__text">{{ message.text }}</p>
            </div>

            <article v-if="message.planId && plans[message.planId]" class="agent-plan"
              :class="planStatusClass(plans[message.planId].status)">
              <header class="agent-plan__head">
                <div>
                  <h3>{{ plans[message.planId].summary || '执行计划' }}</h3>
                  <p>
                    计划 ID：{{ plans[message.planId].planId.slice(0, 8) }}
                    · {{ planProgress(plans[message.planId]) }}
                  </p>
                </div>
                <span class="agent-plan__status">{{ PLAN_LABELS[plans[message.planId].status] }}</span>
              </header>

              <p v-if="plans[message.planId].error" class="agent-plan__error">
                {{ plans[message.planId].error }}
              </p>

              <ol class="agent-steps">
                <li v-for="(step, index) in plans[message.planId].steps" :key="step.id"
                  class="agent-step" :class="stepStatusClass(step.status)">
                  <div class="agent-step__top">
                    <span class="agent-step__index">{{ index + 1 }}</span>
                    <code class="agent-step__tool">{{ step.tool }}</code>
                    <span class="agent-step__risk" :class="riskClass(step.risk)">
                      {{ RISK_LABELS[step.risk] }}
                    </span>
                    <span class="agent-step__status">{{ STEP_LABELS[step.status] || step.status }}</span>
                  </div>
                  <p v-if="step.reason" class="agent-step__reason">{{ step.reason }}</p>
                  <p v-if="step.dependsOn && step.dependsOn.length" class="agent-step__deps">
                    依赖：<code v-for="dep in step.dependsOn" :key="dep">{{ dep }}</code>
                  </p>

                  <details class="agent-step__details">
                    <summary>参数</summary>
                    <pre>{{ stepArgs(step) }}</pre>
                  </details>

                  <details v-if="step.result" class="agent-step__details">
                    <summary>执行结果</summary>
                    <pre>{{ step.result }}</pre>
                  </details>

                  <p v-if="step.error" class="agent-step__error">{{ step.error }}</p>

                  <div v-if="step.status === 'WAITING_CONFIRM'" class="agent-step__guard">
                    <strong>该步骤属于高风险操作，需要单独确认</strong>
                    <button type="button" class="agent-btn agent-btn--danger"
                      :disabled="busyStepId === step.id"
                      @click="onConfirmStep(plans[message.planId].planId, step.id)">
                      {{ busyStepId === step.id ? '确认中…' : '确认执行此步骤' }}
                    </button>
                  </div>
                </li>
              </ol>

              <div v-if="planLogs[plans[message.planId].planId]" class="agent-plan__logs">
                <p v-for="(line, index) in planLogs[plans[message.planId].planId]" :key="index">{{ line }}</p>
              </div>

              <footer v-if="plans[message.planId].status === 'PENDING_CONFIRM' || plans[message.planId].status === 'RUNNING'"
                class="agent-plan__actions">
                <button v-if="plans[message.planId].status === 'PENDING_CONFIRM'" type="button"
                  class="agent-btn agent-btn--primary" :disabled="busyPlanId === plans[message.planId].planId"
                  @click="onConfirmPlan(plans[message.planId].planId)">
                  {{ busyPlanId === plans[message.planId].planId ? '提交中…' : '确认并执行' }}
                </button>
                <button type="button" class="agent-btn agent-btn--ghost"
                  :disabled="busyPlanId === plans[message.planId].planId"
                  @click="onCancelPlan(plans[message.planId].planId)">
                  取消计划
                </button>
                <span v-if="plans[message.planId].status === 'PENDING_CONFIRM'"
                  class="agent-plan__tip">未确认前不会调用任何业务工具</span>
              </footer>
            </article>
          </template>

          <div v-if="sending" class="agent-msg is-assistant">
            <span class="agent-msg__role">AI</span>
            <p class="agent-msg__text agent-msg__text--typing">正在生成计划…</p>
          </div>
        </div>

        <p v-if="errorText" class="agent-panel__error">{{ errorText }}</p>

        <form class="agent-composer" @submit.prevent="send">
          <textarea v-model="input" rows="2" placeholder="例如：查询机场实时状态并列出媒体库照片"
            :disabled="sending" @keydown.enter.exact.prevent="send"></textarea>
          <button type="submit" class="agent-btn agent-btn--primary" :disabled="!canSend">
            {{ sending ? '规划中…' : '发送' }}
          </button>
        </form>
      </section>
    </Transition>

    <button type="button" class="ai-copilot__fab" :aria-expanded="isOpen"
      aria-label="打开 AI 飞行助手" @click="togglePanel">
      <svg class="ai-copilot__fab-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M12 3.5 13.6 9l5.4 1.6-5.4 1.7L12 17.8l-1.6-5.5L5 10.6 10.4 9 12 3.5Z" />
        <path d="M18.5 16.5l.7 2.3 2.3.7-2.3.7-.7 2.3-.7-2.3-2.3-.7 2.3-.7.7-2.3Z" />
      </svg>
      <span class="ai-copilot__label">AI Copilot</span>
    </button>
  </div>
</template>

<style scoped>
.agent-panel {
  display: flex;
  flex-direction: column;
  width: min(480px, calc(100vw - 32px));
  /* 面板底部离视口约 85px（悬浮球 + 底部间距），高度上限需再让开 68px 页头及间隙，
     否则矮视口下会顶到 sticky 页头。 */
  height: min(720px, calc(100dvh - 170px));
  border: 1px solid rgba(56, 189, 248, 0.28);
  border-radius: 18px;
  background: rgba(8, 15, 30, 0.98);
  color: #e2e8f0;
  box-shadow: 0 28px 60px rgba(2, 6, 23, 0.5);
  overflow: hidden;
}

.agent-panel__head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 14px 16px;
  border-bottom: 1px solid rgba(148, 163, 184, 0.16);
  background: linear-gradient(135deg, rgba(15, 23, 42, 0.96), rgba(8, 47, 73, 0.65));
}

.agent-panel__icon {
  display: grid;
  place-items: center;
  flex: none;
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: linear-gradient(135deg, #22d3ee, #6366f1);
  color: #fff;
}

.agent-panel__icon svg {
  width: 20px;
  height: 20px;
}

.agent-panel__title {
  flex: 1;
  min-width: 0;
}

.agent-panel__title h2 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: #f8fafc;
}

.agent-panel__title p {
  margin: 2px 0 0;
  font-size: 11px;
  color: #94a3b8;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.agent-panel__dot {
  flex: none;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #64748b;
}

.agent-panel__dot.is-live {
  background: #34d399;
  box-shadow: 0 0 10px rgba(52, 211, 153, 0.8);
}

.agent-panel__close {
  flex: none;
  width: 28px;
  height: 28px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: #94a3b8;
  font-size: 20px;
  line-height: 1;
  cursor: pointer;
}

.agent-panel__close:hover {
  background: rgba(148, 163, 184, 0.14);
  color: #f8fafc;
}

.agent-chat {
  flex: 1;
  min-height: 0;
  padding: 14px 16px;
  overflow-y: auto;
}

.agent-chat__empty {
  padding: 18px 4px;
  color: #94a3b8;
  font-size: 13px;
  line-height: 1.7;
}

.agent-chat__empty p {
  margin: 0 0 6px;
}

.agent-chat__empty-note {
  color: #67e8f9;
  font-size: 12px;
}

.agent-chat__examples {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 14px;
}

.agent-chat__examples button {
  padding: 6px 10px;
  border: 1px solid rgba(56, 189, 248, 0.24);
  border-radius: 999px;
  background: rgba(14, 116, 144, 0.16);
  color: #a5f3fc;
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.agent-chat__examples button:hover {
  border-color: rgba(56, 189, 248, 0.6);
}

.agent-msg {
  display: flex;
  gap: 8px;
  margin-bottom: 12px;
}

.agent-msg__role {
  flex: none;
  display: grid;
  place-items: center;
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: rgba(148, 163, 184, 0.16);
  color: #cbd5e1;
  font-size: 10px;
  font-weight: 700;
}

.agent-msg.is-user {
  flex-direction: row-reverse;
}

.agent-msg.is-user .agent-msg__role {
  background: linear-gradient(135deg, #22d3ee, #6366f1);
  color: #fff;
}

.agent-msg__text {
  margin: 0;
  padding: 9px 12px;
  border-radius: 12px;
  background: rgba(30, 41, 59, 0.72);
  color: #e2e8f0;
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.agent-msg.is-user .agent-msg__text {
  background: rgba(8, 145, 178, 0.24);
  color: #ecfeff;
}

.agent-msg.is-system .agent-msg__text {
  background: rgba(190, 24, 93, 0.14);
  color: #fecdd3;
}

.agent-msg__text--typing {
  color: #67e8f9;
}

.agent-plan {
  margin: 4px 0 16px 34px;
  border: 1px solid rgba(148, 163, 184, 0.22);
  border-radius: 14px;
  background: rgba(15, 23, 42, 0.78);
  overflow: hidden;
}

.agent-plan.is-running {
  border-color: rgba(34, 211, 238, 0.42);
}

.agent-plan.is-success {
  border-color: rgba(52, 211, 153, 0.42);
}

.agent-plan.is-failed,
.agent-plan.is-invalid {
  border-color: rgba(248, 113, 113, 0.44);
}

.agent-plan__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 10px;
  padding: 12px 13px;
  border-bottom: 1px solid rgba(148, 163, 184, 0.14);
}

.agent-plan__head h3 {
  margin: 0;
  font-size: 13px;
  color: #f8fafc;
}

.agent-plan__head p {
  margin: 3px 0 0;
  font-size: 11px;
  color: #94a3b8;
}

.agent-plan__status {
  flex: none;
  padding: 3px 9px;
  border-radius: 999px;
  background: rgba(148, 163, 184, 0.14);
  color: #cbd5e1;
  font-size: 11px;
  white-space: nowrap;
}

.agent-plan.is-pending_confirm .agent-plan__status {
  background: rgba(250, 204, 21, 0.14);
  color: #fde68a;
}

.agent-plan.is-running .agent-plan__status {
  background: rgba(34, 211, 238, 0.14);
  color: #67e8f9;
}

.agent-plan.is-success .agent-plan__status {
  background: rgba(52, 211, 153, 0.14);
  color: #6ee7b7;
}

.agent-plan.is-failed .agent-plan__status,
.agent-plan.is-invalid .agent-plan__status {
  background: rgba(248, 113, 113, 0.14);
  color: #fca5a5;
}

.agent-plan__error {
  margin: 0;
  padding: 9px 13px;
  background: rgba(127, 29, 29, 0.28);
  color: #fecaca;
  font-size: 12px;
  line-height: 1.55;
}

.agent-steps {
  margin: 0;
  padding: 10px 12px;
  list-style: none;
  display: grid;
  gap: 9px;
}

.agent-step {
  padding: 10px 11px;
  border: 1px solid rgba(148, 163, 184, 0.14);
  border-radius: 10px;
  background: rgba(15, 23, 42, 0.62);
}

.agent-step.is-running {
  border-color: rgba(34, 211, 238, 0.5);
}

.agent-step.is-success {
  border-color: rgba(52, 211, 153, 0.34);
}

.agent-step.is-failed {
  border-color: rgba(248, 113, 113, 0.45);
}

.agent-step.is-waiting_confirm {
  border-color: rgba(251, 146, 60, 0.6);
  background: rgba(124, 45, 18, 0.18);
}

.agent-step__top {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.agent-step__index {
  display: grid;
  place-items: center;
  width: 18px;
  height: 18px;
  border-radius: 50%;
  background: rgba(148, 163, 184, 0.18);
  color: #cbd5e1;
  font-size: 10px;
}

.agent-step__tool {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 12px;
  color: #7dd3fc;
}

.agent-step__risk {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10px;
}

.agent-step__risk.risk-low {
  background: rgba(52, 211, 153, 0.12);
  color: #6ee7b7;
}

.agent-step__risk.risk-medium {
  background: rgba(250, 204, 21, 0.12);
  color: #fde68a;
}

.agent-step__risk.risk-high {
  background: rgba(248, 113, 113, 0.16);
  color: #fca5a5;
}

.agent-step__status {
  margin-left: auto;
  font-size: 10px;
  color: #94a3b8;
}

.agent-step.is-running .agent-step__status {
  color: #67e8f9;
}

.agent-step.is-success .agent-step__status {
  color: #6ee7b7;
}

.agent-step.is-failed .agent-step__status {
  color: #fca5a5;
}

.agent-step.is-waiting_confirm .agent-step__status {
  color: #fdba74;
}

.agent-step__reason {
  margin: 7px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: #cbd5e1;
}

.agent-step__deps {
  margin: 5px 0 0;
  font-size: 11px;
  color: #94a3b8;
}

.agent-step__deps code {
  margin-left: 4px;
  padding: 1px 5px;
  border-radius: 4px;
  background: rgba(148, 163, 184, 0.14);
  color: #cbd5e1;
}

.agent-step__details {
  margin-top: 7px;
  font-size: 11px;
  color: #94a3b8;
}

.agent-step__details summary {
  cursor: pointer;
  color: #67e8f9;
}

.agent-step__details pre {
  margin: 6px 0 0;
  padding: 8px;
  max-height: 220px;
  overflow: auto;
  border-radius: 8px;
  background: rgba(2, 6, 23, 0.72);
  color: #cbd5e1;
  font-size: 11px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-word;
}

.agent-step__error {
  margin: 7px 0 0;
  color: #fca5a5;
  font-size: 12px;
}

.agent-step__guard {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-top: 9px;
  padding: 8px 9px;
  border-radius: 8px;
  background: rgba(154, 52, 18, 0.26);
  color: #fed7aa;
  font-size: 11px;
}

.agent-plan__logs {
  padding: 0 13px 10px;
  color: #94a3b8;
  font-size: 11px;
  line-height: 1.6;
}

.agent-plan__logs p {
  margin: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.agent-plan__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 11px 13px;
  border-top: 1px solid rgba(148, 163, 184, 0.14);
}

.agent-plan__tip {
  margin-left: auto;
  color: #94a3b8;
  font-size: 10.5px;
}

.agent-btn {
  padding: 7px 12px;
  border: 0;
  border-radius: 8px;
  font: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.agent-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.agent-btn--primary {
  background: linear-gradient(135deg, #0891b2, #4f46e5);
  color: #fff;
}

.agent-btn--danger {
  flex: none;
  background: rgba(220, 38, 38, 0.88);
  color: #fff;
}

.agent-btn--ghost {
  border: 1px solid rgba(148, 163, 184, 0.3);
  background: transparent;
  color: #cbd5e1;
}

.agent-panel__error {
  margin: 0;
  padding: 8px 16px;
  background: rgba(127, 29, 29, 0.3);
  color: #fecaca;
  font-size: 11.5px;
}

.agent-composer {
  display: flex;
  gap: 8px;
  padding: 12px 14px 14px;
  border-top: 1px solid rgba(148, 163, 184, 0.16);
  background: rgba(2, 6, 23, 0.4);
}

.agent-composer textarea {
  flex: 1;
  min-height: 44px;
  max-height: 110px;
  padding: 9px 11px;
  border: 1px solid rgba(148, 163, 184, 0.24);
  border-radius: 10px;
  background: rgba(15, 23, 42, 0.85);
  color: #f1f5f9;
  font: inherit;
  font-size: 12.5px;
  line-height: 1.5;
  resize: vertical;
}

.agent-composer textarea:focus {
  outline: none;
  border-color: rgba(34, 211, 238, 0.55);
}

.agent-composer .agent-btn {
  align-self: flex-end;
  padding: 9px 16px;
}

@media (max-width: 640px) {
  .agent-panel {
    width: calc(100vw - 24px);
    /* 移动端页头换行更高、悬浮球为圆形，需为上方的页头留出更多空间 */
    height: calc(100dvh - 200px);
  }

  .agent-plan {
    margin-left: 0;
  }
}
</style>

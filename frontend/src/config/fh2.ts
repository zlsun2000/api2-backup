/**
 * FH2 / DJI Cloud API 2 前端组件地址与鉴权配置。
 *
 * 地址均可通过 Vite 环境变量覆盖，默认使用当前已部署的 ECS + FlightHub 底座。
 * 页面为 HTTP 时必须使用 http / ws；如改为 HTTPS 部署，请同步改用 https / wss。
 */
const DEFAULT_FRONT_HOST = 'http://47.119.187.177'
const DEFAULT_SERVER_HOST = 'http://47.119.187.177:30812'
const DEFAULT_WSS_URL =
  'ws://47.119.187.177:30812/openapi/v0.9/notification/ws/v1/notifications'

/**
 * 部署环境自带的演示 JWT。仅用于访问当前 FlightHub 演示底座；
 * 生产环境请通过 VITE_FH2_TOKEN 注入正式登录颁发的 token。
 */
const DEMO_TOKEN =
  'eyJhbGciOiJIUzUxMiIsImtpZCI6IjU3YmQyNmEwLTYyMDktNGE5My1hNjg4LWY4NzUyYmU1ZDE5MSIsInR5cCI6IkpXVCJ9.eyJhY2NvdW50IjoiZGVmYXVsdCIsImV4cCI6MTkyNDgxOTIwMCwibmJmIjoxNjA5NDU5MjAwLCJvcmdhbml6YXRpb25fdXVpZCI6IjVhNmY5ZDRiLTJhMzgtNGI0Yi04NmY5LTNhNjc4ZGEwYmY4OCIsInByb2plY3RfdXVpZCI6IiIsInN1YiI6ImZoMiIsInVzZXJfaWQiOiJkZWZhdWx0In0.psKQTfTOEVB9fn0OrBW4puoHzIV6C9pgnwk6JqEjpwoPE4D1DDiLAuCbMcH_hpnb8DUZrWvNI6d6X7hQTHzEnQ'

function trimTrailingSlash(value: string): string {
  return value.replace(/\/+$/, '')
}

export const FH2_FRONT_HOST = trimTrailingSlash(
  import.meta.env.VITE_FH2_FRONT_HOST || DEFAULT_FRONT_HOST,
)
export const FH2_SERVER_HOST = trimTrailingSlash(
  import.meta.env.VITE_FH2_SERVER_HOST || DEFAULT_SERVER_HOST,
)
export const FH2_WSS_URL = import.meta.env.VITE_FH2_WSS_URL || DEFAULT_WSS_URL
export const FH2_TOKEN = import.meta.env.VITE_FH2_TOKEN || DEMO_TOKEN
export const FH2_USER_ID = import.meta.env.VITE_FH2_USER_ID || 'paas_test'
export const FH2_PAAS_JS = `${FH2_FRONT_HOST}/paas.js`

export const WAYLINE_API_BASE = `${FH2_SERVER_HOST}/gateway`
export const WAYLINE_RUNTIME_DEPS = `${FH2_FRONT_HOST}/paasjs-demo/sdk-runtime`
export const WAYLINE_SDK_BASE = `${FH2_FRONT_HOST}/paasjs-demo/wayline-edit-sdk`
export const WAYLINE_CESIUM_BASE = `${WAYLINE_RUNTIME_DEPS}/cesium/`
export const FLY_DATA_SDK_BASE = `${FH2_FRONT_HOST}/paasjs-demo/fly-data-sdk`

export const DEFAULT_GATEWAY_SN = 'PFVL9YICNIJGOR'
export const DEFAULT_DRONE_SN = 'PFHSQC5144CS57B1O4N7'

/** 驾驶舱与航线 SDK 在加载前都需要把 token 写入 localStorage。 */
export function prepareFh2Token(): void {
  try {
    localStorage.setItem('x-user-token', FH2_TOKEN)
  } catch {
    // 隐私模式下 localStorage 可能不可写，SDK 仍可通过 auth.headers 取到 token。
  }
}

export function createAuthHeaders(): Record<string, string> {
  return {
    'X-User-Token': FH2_TOKEN,
    user_id: FH2_USER_ID,
  }
}

export function createFh2Auth() {
  return {
    authKeys: ['X-User-Token', 'user_id'],
    headers: createAuthHeaders,
  }
}

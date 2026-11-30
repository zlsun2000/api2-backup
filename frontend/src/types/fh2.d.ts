export interface Fh2Auth {
  authKeys: string[]
  headers: (() => Record<string, string>) | Record<string, string>
}

export interface CockpitCustomButton {
  id: string
  name: string
  tips?: string
  iconUrl?: string
  forwardUrl?: string
  cb?: () => void
}

export interface CockpitModuleConfig {
  visible?: boolean
  features?: Record<string, unknown>
}

export interface CockpitConfig {
  modules?: {
    topBar?: CockpitModuleConfig
    mainLive?: CockpitModuleConfig
    subLive?: CockpitModuleConfig
    map?: CockpitModuleConfig
    deviceList?: CockpitModuleConfig
    [key: string]: CockpitModuleConfig | undefined
  }
  waylinePlanUrl?: string
  cameraAuthVerifyUrl?: string
}

export interface CockpitParams {
  gateway_sn: string
  drone_sn?: string
  map?: boolean
  cockpitConfig?: CockpitConfig
  theme?: string | Record<string, string>
}

export interface Fh2Sdk {
  initConfig(options: { serverUrl: string; wssUrl: string; hostUrl: string }): void
  initNotifyCenter(wssUrl: string, auth: Fh2Auth): void
  loadMap(serverUrl: string, auth: Fh2Auth, wssUrl?: string): void
  loadCockpit(domId: string, params: CockpitParams): void
  destroyCockpit(isEffect?: boolean): void
  setCockpitConfig(config: CockpitConfig): void
  getCockpitConfig(): CockpitConfig
  setCockpitTheme(tokens: Record<string, string>): void
  setCockpitPreset(preset: 'default' | 'tech-blue'): void
  resetCockpitTheme(): void
  subscribe?(event: string, callback: () => void): void
  unsubscribe?(event: string, callback?: () => void): void
}

export interface WaylineMapPosition {
  longitude: number
  latitude: number
  height?: number
}

export interface WaylineEditorAuth {
  authKeys: string[]
  headers: (() => Record<string, string>) | Record<string, string>
}

export interface WaylineEditorOptions {
  api: {
    baseUrl: string
    auth: WaylineEditorAuth
  }
  hostUrl: string
  runtimeDepsBasePath?: string
  ws?: {
    url?: string
    auth?: WaylineEditorAuth
  }
  map?: {
    mode?: 'internal'
    container?: string | HTMLElement
    env?: {
      cesiumBaseUrl?: string
      terrainKey?: string
      terrainHost?: string
      serverUrl?: string
      featureGateway?: string[]
      mapEngine?: 'g' | 't'
    }
    topo?: {
      snList?: string[]
      pollMs?: number
      showFullTopo?: boolean
    }
  }
  oss?: { objectKeyPrefix?: string }
  locale?: { language?: string; messages?: Record<string, string> }
  supportedDrones?: Array<{ drone: number; payloadList: number[] }>
  enabledWaylineTypes?: number[]
  waylineId?: string
  theme?: Record<string, string>
}

export interface WaylineEditorError {
  code: number
  message: string
  data?: unknown
}

/** `WaylineEditor.getMap()` 返回的地图句柄（SDK 只暴露了 recenter 与 raw）。 */
export interface WaylineEditorMapHandle {
  recenter(position: WaylineMapPosition): void | Promise<void>
  readonly raw?: unknown
}

export interface WaylineEditorInstance {
  loadMap(container?: HTMLElement | string, position?: WaylineMapPosition): Promise<void>
  mount(container: HTMLElement): void
  destroy(): void
  create(options?: {
    centerPoint?: { longitude: number; latitude: number }
  }): Promise<{ waylineId: string }>
  render(mode: 'edit' | 'create', params?: {
    waylineId?: string
    defaultPosition?: WaylineMapPosition
    from?: string
  }): void
  on(event: string, callback: (data: unknown) => void): void
  off(event: string, callback: (data: unknown) => void): void
  showDeviceTopo(sns: string[]): void
  setTheme(theme: Record<string, string>): void
  getMap(): Promise<WaylineEditorMapHandle | null>
}

export interface WaylineEditorConstructor {
  new (options: WaylineEditorOptions): WaylineEditorInstance
  concatWayline(name: string, waylineIds: string[]): Promise<string>
  getTopoList(): Promise<unknown[]>
}

export interface FlyDataReplayAuth {
  authKeys: string[]
  headers: () => Record<string, string>
}

export interface FlyDataReplayOptions {
  taskId: string
  hostUrl: string
  api: {
    baseUrl: string
    auth: FlyDataReplayAuth
  }
  runtimeDepsBasePath?: string
  map?: {
    mode?: 'internal' | 'external'
    container?: string | HTMLElement
    env?: {
      cesiumBaseUrl?: string
      terrainKey?: string
      featureGateway?: string[]
    }
    topo?: {
      snList?: string[]
      pollMs?: number
      showFullTopo?: boolean
    }
  }
  features?: Record<string, unknown>
  locale?: { language?: 'zh' | 'en'; messages?: Record<string, unknown> }
  theme?: Record<string, string>
}

export interface FlyDataReplayInstance {
  loadMap(container?: string | HTMLElement): Promise<void>
  mount(container: string | HTMLElement): void
  destroy(): void
  on(event: string, handler: (data: unknown) => void): void
  off(event: string, handler: (data: unknown) => void): void
  setTheme(theme: Record<string, string>): void
  showDeviceTopo(sns: string[]): void
}

export interface FlyDataReplayConstructor {
  new (options: FlyDataReplayOptions): FlyDataReplayInstance
  getTopoList(): Promise<unknown[]>
}

declare global {
  interface Window {
    FH2?: Fh2Sdk
    WaylineEditor?: WaylineEditorConstructor
    FlyDataReplay?: FlyDataReplayConstructor
    Cesium?: unknown
    CESIUM_BASE_URL?: string
    URANUS_LANGUAGE?: Record<string, string>
  }
}

export {}

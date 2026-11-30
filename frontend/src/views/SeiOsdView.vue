<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { DEFAULT_DRONE_SN, DEFAULT_GATEWAY_SN, WAYLINE_CESIUM_BASE } from '../config/fh2'
import {
  fetchSeiStatus,
  seiSocketUrl,
  startSei,
  stopSei,
  type OsdTelemetry,
  type SeiSessionStatus,
  type SeiSocketMessage,
  type SeiTelemetry,
} from '../api/sei'
import { loadScriptOnce, loadStyleOnce, waitForGlobal } from '../composables/useExternalSdk'

type SocketState = 'idle' | 'connecting' | 'open' | 'closed'
type SceneState = 'idle' | 'loading' | 'ready' | 'error'

interface GroundPoint {
  lat: number
  lng: number
  alt: number
}

const sceneEl = ref<HTMLDivElement | null>(null)
const session = ref<SeiSessionStatus | null>(null)
const sei = ref<SeiTelemetry | null>(null)
const osd = ref<OsdTelemetry | null>(null)
const seiFallback = ref(false)
const seiIntervalMs = ref(0)
const osdIntervalMs = ref(0)
const socketState = ref<SocketState>('idle')
const sessionBusy = ref(false)
const sessionError = ref('')
const sceneState = ref<SceneState>('idle')
const sceneError = ref('')
const clock = ref(Date.now())

const showAxes = ref(true)
const showFrustum = ref(true)
const showGroundQuad = ref(true)
const showTrail = ref(true)
/** 把模拟相机的实时卫星画面贴到地图上的黄色贴地四边形内 */
const showCameraTexture = ref(true)
/** 卫星底图：默认关闭，便于单独观察黄框内的相机画面 */
const showBaseMap = ref(true)
const frustumLength = ref(70)
const payloadChoice = ref('')
let lastQuadYawDeg = 0

const seiStamps = ref<number[]>([])
const osdStamps = ref<number[]>([])
/** 演示回放：与 SEI 同步的卫星相机画面（逐帧） */
const demoFrameUrl = ref('')
const demoFrameIndex = ref(-1)
const demoFrameSize = ref('480×270')
const frameImg = ref<HTMLImageElement | null>(null)
let pendingFrameUrl = ''

let cesium: any = null
let viewer: any = null
let bodyEntity: any = null
let armsEntity: any = null
let rotorEntities: any[] = []
let cameraEntity: any = null
let cameraLabelEntity: any = null
let axisForward: any = null
let axisRight: any = null
let axisUp: any = null
let frustumEdges: any[] = []
let farPlaneEntity: any = null
let groundQuadEntity: any = null
let trailEntity: any = null

const baseImageryLayers: any[] = []
/**
 * 黄框贴图使用一个持久的 GPU 纹理（Cesium.Texture），每帧把解码好的 Image 拷进纹理。
 *
 * <p>不能把 URL 或 Image 元素直接交给 ImageMaterialProperty：Cesium 每次因位姿变化重建
 * Entity 材质时，新材质首帧会先绑一张 1×1 白色占位纹理，下一帧才上传图片，10 Hz 重建
 * 就会持续闪白。直接传 Texture 时 Cesium 会立即使用该纹理，不经过白色占位帧。</p>
 */
let quadTexture: any = null
/** 当前材质里绑定的纹理，用于避免重复赋值触发材质重建 */
let quadMaterialTexture: any = null
let quadTextureUrl = ''
let textureLoadToken = 0
let quadStRotationDeg = Number.NaN

let socket: WebSocket | null = null
let reconnectTimer: number | null = null
let clockTimer: number | null = null
let reconnectAttempts = 0
let shouldReconnect = true
let disposed = false
let didFly = false
let bootstrapped = false
const trail: GroundPoint[] = []

function isFiniteNumber(value: number | null | undefined): value is number {
  return typeof value === 'number' && Number.isFinite(value)
}

function num(value: number | null | undefined, digits = 1): string {
  return isFiniteNumber(value) ? value.toFixed(digits) : '--'
}

function deg(value: number | null | undefined, digits = 1): string {
  return isFiniteNumber(value) ? `${value.toFixed(digits)}°` : '--'
}

function meters(value: number | null | undefined, digits = 1): string {
  return isFiniteNumber(value) ? `${value.toFixed(digits)} m` : '--'
}

function secondsText(value: number | null | undefined): string {
  if (!isFiniteNumber(value)) {
    return '--'
  }
  if (value >= 60) {
    return `${Math.floor(value / 60)} 分 ${Math.floor(value % 60)} 秒`
  }
  return `${value.toFixed(1)} 秒`
}

function rateOf(stamps: number[]): number {
  if (stamps.length < 2) {
    return 0
  }
  const span = (stamps[stamps.length - 1] - stamps[0]) / 1000
  return span > 0 ? (stamps.length - 1) / span : 0
}

const seiHz = computed(() => rateOf(seiStamps.value))
const osdHz = computed(() => rateOf(osdStamps.value))
const seiBarWidth = computed(() => Math.min(100, (seiHz.value / 10) * 100))
const osdBarWidth = computed(() => Math.min(100, (osdHz.value / 1.2) * 100))

const seiAge = computed(() => {
  const updatedAt = sei.value?.seiUpdatedAt ?? 0
  return updatedAt > 0 ? Math.max(0, (clock.value - updatedAt) / 1000) : null
})
const fovAge = computed(() => {
  const updatedAt = sei.value?.fovUpdatedAt ?? 0
  return updatedAt > 0 ? Math.max(0, (clock.value - updatedAt) / 1000) : null
})
const osdAge = computed(() => {
  const updatedAt = osd.value?.updatedAt ?? 0
  return updatedAt > 0 ? Math.max(0, (clock.value - updatedAt) / 1000) : null
})

const poseSource = computed(() => {
  if (!sei.value) {
    return '--'
  }
  if (seiFallback.value) {
    return 'OSD 合成'
  }
  if (sei.value.poseSource === 'sei') {
    return 'SEI 原始'
  }
  if (sei.value.poseSource === 'osd') {
    return 'OSD 降级'
  }
  if (sei.value.poseSource === 'demo') {
    return '录制回放'
  }
  return '--'
})
const poseSourceTone = computed(() => {
  if (sei.value?.poseSource === 'sei' && !seiFallback.value) {
    return 'sei'
  }
  return sei.value ? 'osd' : 'none'
})
const fovSource = computed(() => {
  if (!sei.value) {
    return '--'
  }
  if (sei.value.fovSource === 'sei') {
    return 'SEI 原始'
  }
  if (sei.value.fovSource === 'osd-zoom') {
    return 'OSD 倍率推算'
  }
  if (sei.value.fovSource === 'demo') {
    return '录制回放'
  }
  return '默认广角'
})
const fovSourceTone = computed(() => {
  if (sei.value?.fovSource === 'sei') {
    return 'sei'
  }
  return sei.value ? 'osd' : 'none'
})

const socketLabel = computed(() => {
  switch (socketState.value) {
    case 'open':
      return 'WebSocket 已连接'
    case 'connecting':
      return 'WebSocket 连接中'
    case 'closed':
      return 'WebSocket 已断开'
    default:
      return 'WebSocket 未连接'
  }
})

const osdCadence = computed(() => {
  if (osdIntervalMs.value <= 0) {
    return '等待 OSD 帧'
  }
  const seconds = osdIntervalMs.value / 1000
  if (seconds >= 1.5 && seconds <= 3) {
    return `间隔 ${seconds.toFixed(1)} 秒，符合约 2 秒一更`
  }
  return `间隔 ${seconds.toFixed(1)} 秒`
})
const osdCadenceTone = computed(() => {
  const seconds = osdIntervalMs.value / 1000
  return seconds >= 1.5 && seconds <= 3 ? 'good' : 'warn'
})

const banner = computed<{ tone: string; title: string; text: string } | null>(() => {
  if (sceneState.value === 'error') {
    return {
      tone: 'error',
      title: 'Cesium 场景加载失败',
      text: sceneError.value || '请检查 Cesium 资源是否可访问。',
    }
  }
  if (session.value?.active && session.value.demo) {
    const progress = Math.round((session.value.demoProgress ?? 0) * 100)
    const loop = (session.value.demoLoop ?? 0) + 1
    return {
      tone: 'good',
      title: '演示回放 · 内置录制航线',
      text:
        '模拟器码流不含 SEI，正在用录制航线模拟推送（SEI 10 Hz / OSD 0.5 Hz）：' +
        '每帧按该 SEI 的相机位姿从真实卫星瓦片逐像素重采样成像，' +
        `与画面同步传输；Cesium 同时回放飞机位姿与视锥。第 ${loop} 轮 ${progress}%。`,
    }
  }
  if (!session.value?.active) {
    return {
      tone: 'info',
      title: '尚未建立 SEI 订阅会话',
      text: '点击「播放演示 SEI」用内置录制航线模拟推送，或点击「真实订阅」拉取 WHEP 码流并订阅 ArSeiInfo / FovSeiInfo。',
    }
  }
  if (!session.value.liveStarted) {
    return {
      tone: 'warn',
      title: '直播流尚未就绪',
      text: session.value.message || '正在等待 SDK 的直播通道拉起。',
    }
  }
  if ((session.value.seiCount ?? 0) === 0) {
    const frames = session.value.frameCount ?? 0
    const nals = session.value.seiNalCount ?? 0
    return {
      tone: 'warn',
      title: nals > 0 ? '码流含 SEI NAL，等待 ArSeiInfo 回调' : '码流未携带 SEI，场景使用 OSD 推算位姿',
      text:
        `已接收 ${frames} 帧原始码流，检测到 SEI NAL ${nals} 个。` +
        '姿态与 FOV 由飞机航向 + 云台姿态、相机倍率推算，并标注为 OSD 降级；码流出现 SEI 后会自动切回真实 SEI。',
    }
  }
  return {
    tone: 'good',
    title: 'SEI 回调正常',
    text: `已收到 ${session.value.seiCount} 帧 ArSeiInfo，SEI 非全零=${session.value.seiNonZero ? '是' : '否'}。`,
  }
})

const scenePositionText = computed(() => {
  const data = sei.value
  if (!data) {
    return '等待 SEI 数据'
  }
  const lat = data.aircraftLat ?? data.cameraLat
  const lng = data.aircraftLng ?? data.cameraLng
  if (!isFiniteNumber(lat) || !isFiniteNumber(lng)) {
    return '等待飞机位置'
  }
  return `${lat.toFixed(6)}, ${lng.toFixed(6)}`
})

const sceneModeText = computed(() => {
  const name = osd.value?.mode?.name
  if (!name) {
    return '--'
  }
  return `${name} / ${osd.value?.mode?.value ?? '--'}`
})

const payloadOptions = computed(() =>
  (session.value?.availablePayloads ?? [])
    .map((entry) => {
      const index = entry.split(' · ')[0]?.trim() ?? ''
      return { index, label: entry }
    })
    .filter((option) => option.index.length > 0),
)

function syncPayloadChoice() {
  const options = payloadOptions.value
  if (options.length === 0) {
    return
  }
  if (options.some((option) => option.index === payloadChoice.value)) {
    return
  }
  const preferred =
    options.find((option) => option.index === '99-0-0') ??
    options.find((option) => option.label.includes(DEFAULT_DRONE_SN)) ??
    options[0]
  payloadChoice.value = preferred.index
}

/* ---------- WebSocket ---------- */

function connectSocket() {
  if (disposed) {
    return
  }
  if (socket && (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)) {
    return
  }
  socketState.value = 'connecting'
  const ws = new WebSocket(seiSocketUrl())
  socket = ws
  ws.onopen = () => {
    socketState.value = 'open'
    reconnectAttempts = 0
    void loadStatus()
  }
  ws.onmessage = (event) => {
    if (typeof event.data !== 'string') {
      return
    }
    handleSocketMessage(event.data)
  }
  ws.onerror = () => {
    // onclose 会统一处理重连
  }
  ws.onclose = () => {
    socketState.value = 'closed'
    socket = null
    if (shouldReconnect && !disposed) {
      const delay = Math.min(8000, 700 * (reconnectAttempts + 1))
      reconnectAttempts += 1
      reconnectTimer = window.setTimeout(() => {
        reconnectTimer = null
        connectSocket()
      }, delay)
    }
  }
}

function handleSocketMessage(raw: string) {
  let message: SeiSocketMessage
  try {
    message = JSON.parse(raw) as SeiSocketMessage
  } catch {
    return
  }
  if (message.type === 'sei') {
    sei.value = message.data
    seiFallback.value = message.fallback === true
    seiIntervalMs.value = message.intervalMs || 0
    if (message.data.demo && message.data.demoFrameUrl) {
      queueDemoFrame(message.data.demoFrameUrl, message.data.demoFrameIndex ?? -1)
      if (message.data.demoFrameWidth && message.data.demoFrameHeight) {
        demoFrameSize.value = `${message.data.demoFrameWidth}×${message.data.demoFrameHeight}`
      }
    }
    const stamps = [...seiStamps.value, message.sentAt].slice(-14)
    seiStamps.value = stamps
    updateScene()
    return
  }
  if (message.type === 'osd') {
    osd.value = message.data
    osdIntervalMs.value = message.intervalMs || 0
    session.value = message.session
    const stamps = [...osdStamps.value, message.sentAt].slice(-10)
    osdStamps.value = stamps
    return
  }
  if (message.type === 'status') {
    session.value = message.session
  }
}

/* ---------- 会话 ---------- */

async function loadStatus() {
  try {
    const response = await fetchSeiStatus()
    session.value = response.session
    syncPayloadChoice()
  } catch (error) {
    sessionError.value = error instanceof Error ? error.message : String(error)
  }
}

function resetDemoFrame() {
  pendingFrameUrl = ''
  demoFrameUrl.value = ''
  demoFrameIndex.value = -1
}

/** 逐帧播放：同一时刻只保留一个在途请求，上一帧加载完成后再切换，避免 10 Hz 请求堆积。 */
function queueDemoFrame(url: string, index: number) {
  pendingFrameUrl = url
  demoFrameIndex.value = index
  const img = frameImg.value
  if (!img || img.complete) {
    demoFrameUrl.value = url
  }
}

function flushDemoFrame() {
  if (pendingFrameUrl && pendingFrameUrl !== demoFrameUrl.value) {
    demoFrameUrl.value = pendingFrameUrl
  }
}

async function startSession() {
  if (sessionBusy.value || session.value?.active) {
    return
  }
  resetDemoFrame()
  sessionBusy.value = true
  sessionError.value = ''
  try {
    const response = await startSei({
      droneSn: DEFAULT_DRONE_SN,
      dockSn: DEFAULT_GATEWAY_SN,
      payloadIndex: payloadChoice.value || undefined,
    })
    session.value = response.session
    if (!response.success) {
      sessionError.value = response.message || 'SEI 订阅启动失败'
    }
  } catch (error) {
    sessionError.value = error instanceof Error ? error.message : String(error)
  } finally {
    sessionBusy.value = false
  }
}

/** 模拟器码流不含 SEI：用后端内置录制航线模拟 SEI / OSD 推送。 */
async function startDemo() {
  if (sessionBusy.value) {
    return
  }
  resetDemoFrame()
  sessionBusy.value = true
  sessionError.value = ''
  try {
    const response = await startSei({
      droneSn: DEFAULT_DRONE_SN,
      dockSn: DEFAULT_GATEWAY_SN,
      demo: true,
    })
    session.value = response.session
    if (!response.success) {
      sessionError.value = response.message || '演示回放启动失败'
    }
    didFly = false
    trail.length = 0
    if (trailEntity) {
      trailEntity.polyline.positions = []
    }
  } catch (error) {
    sessionError.value = error instanceof Error ? error.message : String(error)
  } finally {
    sessionBusy.value = false
  }
}

async function stopSession() {
  if (sessionBusy.value) {
    return
  }
  resetDemoFrame()
  sessionBusy.value = true
  sessionError.value = ''
  try {
    const response = await stopSei()
    session.value = response.session
  } catch (error) {
    sessionError.value = error instanceof Error ? error.message : String(error)
  } finally {
    sessionBusy.value = false
  }
}

async function bootstrap() {
  if (bootstrapped) {
    return
  }
  bootstrapped = true
  await loadStatus()
  if (!session.value?.active) {
    // 默认进入演示回放：模拟器码流不含 SEI，直接播放内置录制航线
    await startDemo()
  }
}

/* ---------- Cesium 场景 ---------- */

function localPoint(frame: any, east: number, north: number, up: number): any {
  return cesium.Matrix4.multiplyByPoint(
    frame,
    new cesium.Cartesian3(east, north, up),
    new cesium.Cartesian3(),
  )
}

function addPolyline(color: any, width: number, show = false): any {
  return viewer.entities.add({
    show,
    polyline: {
      positions: [],
      width,
      material: color,
      arcType: cesium.ArcType ? cesium.ArcType.NONE : undefined,
    },
  })
}

function addPoint(color: any, size: number): any {
  return viewer.entities.add({
    show: false,
    position: cesium.Cartesian3.fromDegrees(0, 0, 0),
    point: {
      pixelSize: size,
      color,
      outlineColor: cesium.Color.WHITE,
      outlineWidth: 1,
      disableDepthTestDistance: Number.POSITIVE_INFINITY,
    },
  })
}

/**
 * 卫星底图：瓦片统一经后端同源代理（/api/imagery），避免浏览器直连外网瓦片时的
 * CORS / 网络受限问题。优先 Bing Aerial（WGS84/Web 墨卡托，与 SEI 坐标对齐），
 * 连续失败时依次退回 Esri World Imagery、高德卫星；全部不可用时保留深色地球，
 * 不影响视锥绘制。
 */
function addSatelliteImagery() {
  if (!viewer || !cesium) {
    return
  }
  const layers = viewer.imageryLayers
  const tilingScheme = new cesium.WebMercatorTilingScheme()
  const credits: Record<'bing' | 'esri' | 'gaode', string> = {
    bing: 'Bing Aerial',
    esri: 'Esri World Imagery',
    gaode: 'AutoNavi',
  }

  const addLayer = (
    source: 'bing' | 'esri' | 'gaode',
    maximumLevel: number,
    onFailed?: () => void,
  ) => {
    const provider = new cesium.UrlTemplateImageryProvider({
      url: `/api/imagery/${source}/{z}/{x}/{y}`,
      tilingScheme,
      maximumLevel,
      credit: credits[source],
    })
    const layer = layers.addImageryProvider(provider)
    layer.show = showBaseMap.value
    baseImageryLayers.push(layer)
    let failures = 0
    provider.errorEvent.addEventListener(() => {
      failures += 1
      if (!onFailed || failures !== 6) {
        return
      }
      try {
        layers.remove(layer, true)
      } catch {
        // 图层已移除
      }
      const index = baseImageryLayers.indexOf(layer)
      if (index >= 0) {
        baseImageryLayers.splice(index, 1)
      }
      onFailed()
    })
    viewer?.scene.requestRender()
  }

  const addGaode = () => {
    try {
      addLayer('gaode', 18)
    } catch (error) {
      console.warn('[SEI] 高德卫星底图不可用', error)
    }
  }

  const addEsri = () => {
    try {
      addLayer('esri', 19, () => {
        console.warn('[SEI] Esri 卫星底图连续失败，切换高德卫星')
        addGaode()
      })
    } catch (error) {
      console.warn('[SEI] Esri 卫星底图初始化失败，切换高德卫星', error)
      addGaode()
    }
  }

  try {
    addLayer('bing', 19, () => {
      console.warn('[SEI] Bing 卫星底图连续失败，切换 Esri World Imagery')
      addEsri()
    })
  } catch (error) {
    console.warn('[SEI] Bing 卫星底图初始化失败，切换 Esri World Imagery', error)
    addEsri()
  }
}

function createSceneEntities() {
  bodyEntity = viewer.entities.add({
    show: false,
    position: cesium.Cartesian3.fromDegrees(0, 0, 0),
    box: {
      dimensions: new cesium.Cartesian3(1.0, 1.5, 0.32),
      material: cesium.Color.fromCssColorString('#22d3ee').withAlpha(0.9),
      outline: true,
      outlineColor: cesium.Color.fromCssColorString('#e0f2fe'),
    },
  })
  armsEntity = addPolyline(cesium.Color.fromCssColorString('#cbd5e1'), 2)
  rotorEntities = [0, 1, 2, 3].map(() => addPoint(cesium.Color.fromCssColorString('#67e8f9'), 7))
  cameraEntity = addPoint(cesium.Color.fromCssColorString('#f472b6'), 9)
  cameraLabelEntity = viewer.entities.add({
    show: false,
    position: cesium.Cartesian3.fromDegrees(0, 0, 0),
    label: {
      text: 'CAM',
      font: '12px "Segoe UI", sans-serif',
      fillColor: cesium.Color.fromCssColorString('#fbcfe8'),
      showBackground: true,
      backgroundColor: cesium.Color.fromCssColorString('#0f172a').withAlpha(0.7),
      pixelOffset: new cesium.Cartesian2(0, -22),
      verticalOrigin: cesium.VerticalOrigin.BOTTOM,
      disableDepthTestDistance: Number.POSITIVE_INFINITY,
    },
  })

  axisForward = addPolyline(cesium.Color.fromCssColorString('#ef4444'), 3)
  axisRight = addPolyline(cesium.Color.fromCssColorString('#22c55e'), 3)
  axisUp = addPolyline(cesium.Color.fromCssColorString('#3b82f6'), 3)

  frustumEdges = [0, 1, 2, 3].map(() =>
    addPolyline(cesium.Color.fromCssColorString('#facc15').withAlpha(0.85), 2),
  )
  farPlaneEntity = addPolyline(cesium.Color.fromCssColorString('#facc15').withAlpha(0.6), 1)

  groundQuadEntity = viewer.entities.add({
    show: false,
    polygon: {
      hierarchy: new cesium.PolygonHierarchy([]),
      perPositionHeight: true,
      material: cesium.Color.fromCssColorString('#fbbf24').withAlpha(0.28),
      outline: true,
      outlineColor: cesium.Color.fromCssColorString('#fbbf24').withAlpha(0.9),
    },
  })

  trailEntity = addPolyline(cesium.Color.fromCssColorString('#38bdf8').withAlpha(0.8), 2)
}

async function initScene() {
  if (viewer) {
    destroyQuadTexture()
    try {
      viewer.destroy()
    } catch {
      // 重试加载时忽略旧实例异常
    }
    viewer = null
  }
  sceneState.value = 'loading'
  sceneError.value = ''
  try {
    window.CESIUM_BASE_URL = WAYLINE_CESIUM_BASE
    await loadStyleOnce(`${WAYLINE_CESIUM_BASE}Widgets/widgets.css`)
    await loadScriptOnce(`${WAYLINE_CESIUM_BASE}Cesium.js`)
    cesium = await waitForGlobal(() => window.Cesium, 30_000, 'Cesium')
    if (disposed) {
      return
    }
    const container = sceneEl.value
    if (!container) {
      throw new Error('Cesium 容器未就绪')
    }

    viewer = new cesium.Viewer(container, {
      baseLayer: false,
      baseLayerPicker: false,
      geocoder: false,
      homeButton: false,
      sceneModePicker: false,
      navigationHelpButton: false,
      animation: false,
      timeline: false,
      fullscreenButton: false,
      infoBox: false,
      selectionIndicator: false,
      shouldAnimate: true,
      requestRenderMode: true,
      maximumRenderTimeChange: Infinity,
    })
    viewer.scene.globe.baseColor = cesium.Color.fromCssColorString('#0b1726')
    if (viewer.scene.skyAtmosphere) {
      viewer.scene.skyAtmosphere.show = true
    }
    if (viewer.scene.fog) {
      viewer.scene.fog.enabled = false
    }
    if (viewer.cesiumWidget?.creditContainer) {
      viewer.cesiumWidget.creditContainer.style.display = 'none'
    }

    addSatelliteImagery()

    createSceneEntities()
    viewer.scene.requestRender()
    sceneState.value = 'ready'
  } catch (error) {
    sceneState.value = 'error'
    sceneError.value = error instanceof Error ? error.message : String(error)
  }
}

function cameraBasis(yawDeg: number, pitchDeg: number, rollDeg: number) {
  const yaw = cesium.Math.toRadians(yawDeg)
  const pitch = cesium.Math.toRadians(pitchDeg)
  const roll = cesium.Math.toRadians(rollDeg)
  const cp = Math.cos(pitch)
  const forward = [Math.sin(yaw) * cp, Math.cos(yaw) * cp, Math.sin(pitch)]
  const right0 = [Math.cos(yaw), -Math.sin(yaw), 0]
  const up0 = [
    right0[1] * forward[2] - right0[2] * forward[1],
    right0[2] * forward[0] - right0[0] * forward[2],
    right0[0] * forward[1] - right0[1] * forward[0],
  ]
  const cr = Math.cos(roll)
  const sr = Math.sin(roll)
  const right = [
    right0[0] * cr + up0[0] * sr,
    right0[1] * cr + up0[1] * sr,
    right0[2] * cr + up0[2] * sr,
  ]
  const up = [
    -right0[0] * sr + up0[0] * cr,
    -right0[1] * sr + up0[1] * cr,
    -right0[2] * sr + up0[2] * cr,
  ]
  return { forward, right, up }
}

function distanceBetween(a: GroundPoint, lat: number, lng: number): number {
  const dy = (lat - a.lat) * 111_320
  const dx = (lng - a.lng) * 111_320 * Math.cos((lat * Math.PI) / 180)
  return Math.hypot(dx, dy)
}

/**
 * 贴地四边形材质：演示回放时把当前帧的模拟相机卫星画面贴进黄框内，
 * 纹理按相机偏航旋转对齐视锥落点；无画面时回退为半透明黄色填充。
 */
function applyQuadFill() {
  if (!groundQuadEntity || !cesium) {
    return
  }
  const quad = groundQuadEntity.polygon
  if (quad.material instanceof cesium.ImageMaterialProperty) {
    quad.material = cesium.Color.fromCssColorString('#fbbf24').withAlpha(0.28)
    quad.stRotation = 0
    quadStRotationDeg = 0
    quadMaterialTexture = null
    viewer?.scene.requestRender()
  }
}

function setQuadRotation(yawDeg: number) {
  if (!groundQuadEntity || !cesium) {
    return
  }
  if (Number.isFinite(quadStRotationDeg) && Math.abs(yawDeg - quadStRotationDeg) < 0.5) {
    return
  }
  groundQuadEntity.polygon.stRotation = cesium.Math.toRadians(yawDeg)
  quadStRotationDeg = yawDeg
}

function createQuadTexture(image: HTMLImageElement): any {
  if (!viewer || !viewer.scene?.context || !cesium.Texture || !cesium.Sampler) {
    return null
  }
  try {
    const texture = new cesium.Texture({
      context: viewer.scene.context,
      source: image,
      sampler: new cesium.Sampler({
        minificationFilter: cesium.TextureMinificationFilter.LINEAR,
        magnificationFilter: cesium.TextureMagnificationFilter.LINEAR,
      }),
    })
    // Entity 每次重建材质都会复用同一纹理并被旧材质 destroy：这里屏蔽销毁，纹理由本组件统一管理。
    const originalDestroy = texture.destroy
    texture.destroy = () => {}
    ;(texture as any).__originalDestroy = originalDestroy.bind(texture)
    return texture
  } catch (error) {
    console.warn('[SEI] 创建黄框贴图纹理失败', error)
    return null
  }
}

function destroyQuadTexture() {
  const texture = quadTexture
  quadTexture = null
  quadMaterialTexture = null
  if (!texture) {
    return
  }
  const destroy = (texture as any).__originalDestroy
  if (typeof destroy === 'function') {
    try {
      destroy()
    } catch {
      // 上下文已销毁时忽略
    }
  }
}

/** 把已解码的帧拷进持久纹理；尺寸变化时重建纹理。 */
function uploadQuadTexture(image: HTMLImageElement): any {
  if (!cesium || !viewer) {
    return null
  }
  const width = image.naturalWidth || image.width
  const height = image.naturalHeight || image.height
  if (quadTexture && quadTexture.width === width && quadTexture.height === height) {
    try {
      quadTexture.copyFrom({ source: image })
      return quadTexture
    } catch (error) {
      console.warn('[SEI] 更新黄框贴图纹理失败，重建纹理', error)
    }
  }
  destroyQuadTexture()
  quadTexture = createQuadTexture(image)
  return quadTexture
}

function applyQuadTexture(yawDeg: number) {
  if (!groundQuadEntity || !cesium || !quadTexture) {
    return
  }
  const quad = groundQuadEntity.polygon
  if (!(quad.material instanceof cesium.ImageMaterialProperty)) {
    quad.material = new cesium.ImageMaterialProperty({
      image: quadTexture,
      color: cesium.Color.WHITE,
      transparent: false,
    })
    quadMaterialTexture = quadTexture
    quadStRotationDeg = Number.NaN
  } else if (quadMaterialTexture !== quadTexture) {
    quad.material.image = quadTexture
    quadMaterialTexture = quadTexture
  }
  setQuadRotation(yawDeg)
  viewer?.scene.requestRender()
}

function loadFrameTexture(url: string) {
  if (!url || url === quadTextureUrl) {
    return
  }
  quadTextureUrl = url
  const token = ++textureLoadToken
  const image = new Image()
  image.decoding = 'async'
  image.onload = () => {
    if (token !== textureLoadToken || !showCameraTexture.value) {
      return
    }
    if (!uploadQuadTexture(image)) {
      return
    }
    applyQuadTexture(lastQuadYawDeg)
  }
  image.onerror = () => {
    if (token === textureLoadToken) {
      quadTextureUrl = ''
    }
  }
  image.src = url
}

function clearQuadTexture() {
  quadTextureUrl = ''
  textureLoadToken += 1
  applyQuadFill()
}

function applyGroundQuadMaterial(yawDeg: number) {
  if (!groundQuadEntity || !cesium) {
    return
  }
  lastQuadYawDeg = yawDeg
  if (!showCameraTexture.value) {
    if (groundQuadEntity.polygon.material instanceof cesium.ImageMaterialProperty) {
      clearQuadTexture()
    }
    return
  }
  if (quadTexture) {
    // 纹理已常驻，每帧只拷内容/更新旋转，不触发材质重建，也就不会出现占位白帧
    if (groundQuadEntity.polygon.material instanceof cesium.ImageMaterialProperty) {
      setQuadRotation(yawDeg)
    } else {
      applyQuadTexture(yawDeg)
    }
    return
  }
  if (demoFrameUrl.value) {
    loadFrameTexture(demoFrameUrl.value)
  } else {
    applyQuadFill()
  }
}

function updateScene() {
  if (!viewer || !cesium || !sei.value) {
    return
  }
  const data = sei.value
  const hasAircraft =
    isFiniteNumber(data.aircraftLat) &&
    isFiniteNumber(data.aircraftLng) &&
    isFiniteNumber(data.aircraftHeight)
  const hasCamera = isFiniteNumber(data.cameraLat) && isFiniteNumber(data.cameraLng)
  if (!hasAircraft && !hasCamera) {
    return
  }

  const lat = hasAircraft ? (data.aircraftLat as number) : (data.cameraLat as number)
  const lng = hasAircraft ? (data.aircraftLng as number) : (data.cameraLng as number)
  const groundAlt = hasAircraft ? (data.aircraftElevation ?? 0) : 0
  const relativeAlt = hasAircraft ? (data.aircraftHeight as number) : (data.cameraHeight ?? 0)
  const absoluteAlt = groundAlt + relativeAlt
  const aircraftPos = cesium.Cartesian3.fromDegrees(lng, lat, absoluteAlt)

  const camLat = hasCamera ? (data.cameraLat as number) : lat
  const camLng = hasCamera ? (data.cameraLng as number) : lng
  const cameraPos = cesium.Cartesian3.fromDegrees(camLng, camLat, absoluteAlt)
  const frame = cesium.Transforms.eastNorthUpToFixedFrame(cameraPos)

  const heading = data.aircraftHeading ?? 0
  const yaw = data.poseYaw ?? heading + (data.gimbalYaw ?? 0)
  const pitch = data.posePitch ?? data.gimbalPitch ?? 0
  const roll = data.poseRoll ?? data.gimbalRoll ?? 0
  const hasPose =
    isFiniteNumber(data.poseYaw) ||
    isFiniteNumber(data.gimbalYaw) ||
    isFiniteNumber(data.aircraftHeading)

  if (bodyEntity) {
    bodyEntity.position = aircraftPos
    bodyEntity.orientation = cesium.Transforms.headingPitchRollQuaternion(
      aircraftPos,
      new cesium.HeadingPitchRoll(cesium.Math.toRadians(heading), 0, 0),
    )
    bodyEntity.show = true
  }

  if (armsEntity) {
    const center = localPoint(frame, 0, 0, 0.12)
    const points: any[] = []
    for (let index = 0; index < 4; index += 1) {
      const angle = cesium.Math.toRadians(heading + 45 + index * 90)
      const tip = localPoint(frame, Math.sin(angle) * 1.35, Math.cos(angle) * 1.35, 0.12)
      points.push(center, tip)
      if (rotorEntities[index]) {
        rotorEntities[index].position = tip
        rotorEntities[index].show = true
      }
    }
    armsEntity.polyline.positions = points
    armsEntity.show = true
  }

  if (cameraEntity) {
    cameraEntity.position = cameraPos
    cameraEntity.show = true
  }
  if (cameraLabelEntity) {
    cameraLabelEntity.position = cameraPos
    cameraLabelEntity.show = true
  }

  if (hasPose) {
    const { forward, right, up } = cameraBasis(yaw, pitch, roll)
    const axisLength = 9
    if (axisForward) {
      axisForward.polyline.positions = [
        cameraPos,
        localPoint(frame, forward[0] * axisLength, forward[1] * axisLength, forward[2] * axisLength),
      ]
      axisForward.show = showAxes.value
    }
    if (axisRight) {
      axisRight.polyline.positions = [
        cameraPos,
        localPoint(frame, right[0] * axisLength, right[1] * axisLength, right[2] * axisLength),
      ]
      axisRight.show = showAxes.value
    }
    if (axisUp) {
      axisUp.polyline.positions = [
        cameraPos,
        localPoint(frame, up[0] * axisLength, up[1] * axisLength, up[2] * axisLength),
      ]
      axisUp.show = showAxes.value
    }

    const hFov = data.hFovDeg ?? 84
    const vFov = data.vFovDeg ?? 50
    const tanH = Math.tan(cesium.Math.toRadians(hFov / 2))
    const tanV = Math.tan(cesium.Math.toRadians(vFov / 2))
    const cornerDirs = [
      [forward[0] - right[0] * tanH + up[0] * tanV, forward[1] - right[1] * tanH + up[1] * tanV, forward[2] - right[2] * tanH + up[2] * tanV],
      [forward[0] + right[0] * tanH + up[0] * tanV, forward[1] + right[1] * tanH + up[1] * tanV, forward[2] + right[2] * tanH + up[2] * tanV],
      [forward[0] + right[0] * tanH - up[0] * tanV, forward[1] + right[1] * tanH - up[1] * tanV, forward[2] + right[2] * tanH - up[2] * tanV],
      [forward[0] - right[0] * tanH - up[0] * tanV, forward[1] - right[1] * tanH - up[1] * tanV, forward[2] - right[2] * tanH - up[2] * tanV],
    ].map((corner) => {
      const length = Math.hypot(corner[0], corner[1], corner[2]) || 1
      return [corner[0] / length, corner[1] / length, corner[2] / length]
    })

    const distance = Math.max(10, frustumLength.value)
    const corners = cornerDirs.map((corner) =>
      localPoint(frame, corner[0] * distance, corner[1] * distance, corner[2] * distance),
    )
    frustumEdges.forEach((entity, index) => {
      entity.polyline.positions = [cameraPos, corners[index]]
      entity.show = showFrustum.value
    })
    if (farPlaneEntity) {
      farPlaneEntity.polyline.positions = [...corners, corners[0]]
      farPlaneEntity.show = showFrustum.value
    }

    const groundPoints: any[] = []
    if (showGroundQuad.value && relativeAlt > 0.5) {
      for (const corner of cornerDirs) {
        if (corner[2] > -0.05) {
          continue
        }
        const travel = relativeAlt / -corner[2]
        if (!Number.isFinite(travel) || travel <= 0 || travel > 4000) {
          continue
        }
        groundPoints.push(
          localPoint(frame, corner[0] * travel, corner[1] * travel, corner[2] * travel),
        )
      }
    }
    if (groundQuadEntity) {
      if (groundPoints.length >= 3) {
        groundQuadEntity.polygon.hierarchy = new cesium.PolygonHierarchy(groundPoints)
        lastQuadYawDeg = yaw
        applyGroundQuadMaterial(yaw)
        groundQuadEntity.show = true
      } else {
        groundQuadEntity.show = false
      }
    }
  } else if (axisForward) {
    axisForward.show = false
    if (axisRight) axisRight.show = false
    if (axisUp) axisUp.show = false
    frustumEdges.forEach((entity) => {
      entity.show = false
    })
    if (farPlaneEntity) farPlaneEntity.show = false
    if (groundQuadEntity) groundQuadEntity.show = false
  }

  if (showTrail.value) {
    const last = trail[trail.length - 1]
    if (!last || distanceBetween(last, lat, lng) > 1.5) {
      trail.push({ lat, lng, alt: absoluteAlt })
      if (trail.length > 500) {
        trail.shift()
      }
    }
    if (trailEntity) {
      trailEntity.polyline.positions = trail.map((point) =>
        cesium.Cartesian3.fromDegrees(point.lng, point.lat, point.alt),
      )
      trailEntity.show = trail.length > 1
    }
  } else if (trailEntity) {
    trailEntity.show = false
  }

  if (!didFly) {
    didFly = true
    focusAircraft()
  }
  viewer.scene.requestRender()
}

function focusAircraft() {
  if (!viewer || !cesium || !sei.value) {
    return
  }
  const data = sei.value
  const lat = data.aircraftLat ?? data.cameraLat
  const lng = data.aircraftLng ?? data.cameraLng
  if (!isFiniteNumber(lat) || !isFiniteNumber(lng)) {
    return
  }
  const alt =
    (data.aircraftElevation ?? 0) + (data.aircraftHeight ?? data.cameraHeight ?? 0)
  viewer.camera.flyTo({
    destination: cesium.Cartesian3.fromDegrees(lng, lat, alt + 160),
    orientation: {
      heading: 0,
      pitch: cesium.Math.toRadians(-55),
      roll: 0,
    },
    duration: 1.4,
  })
}

watch([showAxes, showFrustum, showGroundQuad, showTrail, frustumLength], () => {
  updateScene()
})

// 帧加载完成或切换贴图开关时，同步更新黄框内的相机画面
watch(demoFrameUrl, (url) => {
  if (!url) {
    clearQuadTexture()
    return
  }
  if (showCameraTexture.value) {
    loadFrameTexture(url)
  }
})

watch(showCameraTexture, () => {
  applyGroundQuadMaterial(lastQuadYawDeg)
  viewer?.scene.requestRender()
})

watch(showBaseMap, (visible) => {
  baseImageryLayers.forEach((layer) => {
    layer.show = visible
  })
  viewer?.scene.requestRender()
})

onMounted(async () => {
  await nextTick()
  clockTimer = window.setInterval(() => {
    clock.value = Date.now()
  }, 1000)
  void initScene()
  void bootstrap()
  connectSocket()
})

onUnmounted(() => {
  disposed = true
  shouldReconnect = false
  if (reconnectTimer !== null) {
    window.clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  if (clockTimer !== null) {
    window.clearInterval(clockTimer)
    clockTimer = null
  }
  if (socket) {
    socket.onopen = null
    socket.onmessage = null
    socket.onerror = null
    socket.onclose = null
    try {
      socket.close()
    } catch {
      // 关闭阶段忽略
    }
    socket = null
  }
  if (viewer) {
    destroyQuadTexture()
    try {
      viewer.destroy()
    } catch {
      // Cesium 卸载阶段忽略
    }
    viewer = null
  }
})
</script>

<template>
  <div class="sei-page">
    <header class="sei-head">
      <div>
        <span class="module-page__eyebrow">TELEMETRY / SEI & OSD</span>
        <h1 class="sei-head__title">SEI 与 OSD</h1>
        <p class="sei-head__sub">
          订阅 ArSeiInfo / FovSeiInfo 解析相机姿态与视场角，经 WebSocket 推送到前端；
          在 Cesium 中绘制飞机模型、相机三轴、视锥与贴地四边形，并与 OSD 频率对照。
        </p>
      </div>
      <div class="sei-head__actions">
        <span class="sei-ws-chip" :class="`is-${socketState}`">{{ socketLabel }}</span>
        <button type="button" class="sei-ghost-button" @click="connectSocket">重连推送</button>
        <button
          v-if="!session?.active"
          type="button"
          class="sei-primary-button"
          :disabled="sessionBusy"
          @click="startDemo"
        >
          {{ sessionBusy ? '准备中…' : '播放演示 SEI' }}
        </button>
        <button
          v-if="!session?.active"
          type="button"
          class="sei-ghost-button"
          :disabled="sessionBusy"
          @click="startSession"
        >
          {{ sessionBusy ? '连接中…' : '真实订阅' }}
        </button>
        <button
          v-else
          type="button"
          class="sei-ghost-button"
          :disabled="sessionBusy"
          @click="stopSession"
        >
          {{ sessionBusy ? '停止中…' : session?.demo ? '停止演示' : '停止订阅' }}
        </button>
      </div>
    </header>

    <p v-if="sessionError" class="sei-alert">{{ sessionError }}</p>
    <p v-if="banner" class="sei-banner" :class="`is-${banner.tone}`">
      <strong>{{ banner.title }}</strong>
      <span>{{ banner.text }}</span>
    </p>

    <div class="sei-layout">
      <section class="sei-stage panel">
        <div ref="sceneEl" class="sei-canvas"></div>

        <div class="sei-stage__top">
          <span class="sei-map-chip">飞机 {{ scenePositionText }}</span>
          <span class="sei-map-chip">模式 {{ sceneModeText }}</span>
          <span class="sei-map-chip">高度 {{ meters(sei?.aircraftHeight) }}</span>
          <button type="button" class="sei-map-button" @click="focusAircraft">定位飞机</button>
        </div>

        <div class="sei-stage__tools">
          <label class="sei-toggle">
            <input v-model="showBaseMap" type="checkbox" />
            卫星底图
          </label>
          <label class="sei-toggle">
            <input v-model="showAxes" type="checkbox" />
            相机三轴
          </label>
          <label class="sei-toggle">
            <input v-model="showFrustum" type="checkbox" />
            视锥
          </label>
          <label class="sei-toggle">
            <input v-model="showGroundQuad" type="checkbox" />
            贴地四边形
          </label>
          <label class="sei-toggle">
            <input v-model="showCameraTexture" type="checkbox" />
            相机画面
          </label>
          <label class="sei-toggle">
            <input v-model="showTrail" type="checkbox" />
            飞行轨迹
          </label>
          <label class="sei-range">
            <span>视锥长度 {{ frustumLength }} m</span>
            <input v-model.number="frustumLength" type="range" min="20" max="220" step="10" />
          </label>
        </div>

        <div class="sei-stage__legend">
          <span><i class="is-forward"></i>前向 X</span>
          <span><i class="is-right"></i>右向 Y</span>
          <span><i class="is-up"></i>上向 Z</span>
          <span><i class="is-frustum"></i>视锥</span>
          <span><i class="is-ground"></i>贴地投影 · 相机画面</span>
        </div>

        <div v-if="sceneState === 'loading'" class="sei-scene-overlay">
          <span class="tasks-spinner"></span>
          <strong>正在初始化 Cesium 场景</strong>
          <p>首次加载 Cesium.js 需要一些时间。</p>
        </div>
        <div v-else-if="sceneState === 'error'" class="sei-scene-overlay is-error">
          <strong>Cesium 场景加载失败</strong>
          <p>{{ sceneError }}</p>
          <button type="button" class="sei-primary-button" @click="initScene">重新加载场景</button>
        </div>
      </section>

      <aside class="sei-panel">
        <section class="sei-card">
          <header class="sei-card__head">
            <h2>模拟相机画面 · 卫星图逐帧</h2>
            <span class="sei-source-chip" :class="demoFrameUrl ? 'is-sei' : 'is-osd'">
              {{ demoFrameIndex >= 0 ? `帧 #${demoFrameIndex}` : '等待帧' }}
            </span>
          </header>
          <div class="sei-video">
            <img
              v-if="demoFrameUrl"
              ref="frameImg"
              :src="demoFrameUrl"
              :width="480"
              :height="270"
              alt="模拟相机视角下的卫星画面"
              @load="flushDemoFrame"
              @error="flushDemoFrame"
            />
            <div v-else class="sei-video__empty">
              {{ session?.demo ? '正在渲染卫星帧…' : '演示回放未启动' }}
            </div>
            <div v-if="demoFrameUrl" class="sei-video__crosshair"></div>
            <div class="sei-video__hud">
              <span>SEI 10 Hz</span>
              <span>{{ demoFrameSize }}</span>
              <span>Esri 卫星</span>
            </div>
          </div>
          <p class="sei-hint">
            每一帧按对应 SEI 的相机位姿，从真实 Esri 卫星瓦片逐像素重采样成像，并随 SEI 逐帧播放；
            同时实时贴到地图上的黄色贴地四边形内（可用「相机画面」开关关闭贴图）。
          </p>
        </section>

        <section class="sei-card">
          <header class="sei-card__head">
            <h2>会话与频率</h2>
            <span class="sei-state-chip" :class="{ 'is-live': session?.active }">
              {{ session?.active ? '订阅中' : '未订阅' }}
            </span>
          </header>
          <dl class="sei-kv">
            <div>
              <dt>SEI 回调</dt>
              <dd>{{ session?.seiCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>FOV 回调</dt>
              <dd>{{ session?.fovCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>OSD 回调</dt>
              <dd>{{ session?.osdCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>码流帧数</dt>
              <dd>{{ session?.frameCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>SEI NAL</dt>
              <dd>{{ session?.seiNalCount ?? 0 }}</dd>
            </div>
            <div>
              <dt>SEI 消息间隔</dt>
              <dd>{{ seiIntervalMs > 0 ? secondsText(seiIntervalMs / 1000) : '--' }}</dd>
            </div>
            <div>
              <dt>最后 SEI</dt>
              <dd>{{ secondsText(seiAge) }} 前</dd>
            </div>
            <div>
              <dt>最后 FOV</dt>
              <dd>{{ secondsText(fovAge) }} 前</dd>
            </div>
            <div v-if="session?.demo">
              <dt>演示进度</dt>
              <dd>
                第 {{ (session.demoLoop ?? 0) + 1 }} 轮 ·
                {{ Math.round((session.demoProgress ?? 0) * 100) }}%
              </dd>
            </div>
          </dl>

          <div class="sei-rate">
            <div>
              <span>SEI 推送</span>
              <div class="sei-rate__bar"><i class="is-sei" :style="{ width: `${seiBarWidth}%` }"></i></div>
              <em>{{ seiHz.toFixed(1) }} Hz</em>
            </div>
            <div>
              <span>OSD 推送</span>
              <div class="sei-rate__bar"><i class="is-osd" :style="{ width: `${osdBarWidth}%` }"></i></div>
              <em>{{ osdHz.toFixed(1) }} Hz</em>
            </div>
          </div>

          <p class="sei-cadence" :class="`is-${osdCadenceTone}`">
            OSD {{ osdCadence }} · 最后 OSD {{ secondsText(osdAge) }} 前
          </p>

          <label class="sei-payload">
            <span>直播负载</span>
            <select v-model="payloadChoice" :disabled="sessionBusy || session?.active">
              <option v-if="payloadOptions.length === 0" value="">自动选择</option>
              <option v-for="option in payloadOptions" :key="option.index" :value="option.index">
                {{ option.label }}
              </option>
            </select>
          </label>
          <p class="sei-hint">
            直播通道：{{
              session?.demo ? '演示回放（模拟）' : session?.liveStarted ? 'WHEP 已拉起' : '未拉起'
            }}
            · 当前负载 {{ session?.payloadIndex || '--' }}
          </p>
          <p class="sei-hint">
            SEI 通常由主云台相机（99-0-0）下发；切换负载需先停止订阅，再重新开始。
          </p>
        </section>

        <section class="sei-card">
          <header class="sei-card__head">
            <h2>相机位姿 · ArSeiInfo</h2>
            <span class="sei-source-chip" :class="`is-${poseSourceTone}`">{{ poseSource }}</span>
          </header>
          <dl class="sei-kv">
            <div>
              <dt>偏航 Yaw</dt>
              <dd>{{ deg(sei?.poseYaw ?? sei?.gimbalYaw) }}</dd>
            </div>
            <div>
              <dt>俯仰 Pitch</dt>
              <dd>{{ deg(sei?.posePitch ?? sei?.gimbalPitch) }}</dd>
            </div>
            <div>
              <dt>横滚 Roll</dt>
              <dd>{{ deg(sei?.poseRoll ?? sei?.gimbalRoll) }}</dd>
            </div>
            <div>
              <dt>飞机航向</dt>
              <dd>{{ deg(sei?.aircraftHeading) }}</dd>
            </div>
            <div>
              <dt>云台 Yaw</dt>
              <dd>{{ deg(sei?.gimbalYaw) }}</dd>
            </div>
            <div>
              <dt>云台 Pitch</dt>
              <dd>{{ deg(sei?.gimbalPitch) }}</dd>
            </div>
            <div>
              <dt>相机坐标</dt>
              <dd class="is-compact">
                {{ num(sei?.cameraLat, 6) }}, {{ num(sei?.cameraLng, 6) }}
              </dd>
            </div>
            <div>
              <dt>位置来源</dt>
              <dd>{{ sei?.positionSource || '--' }}</dd>
            </div>
          </dl>
        </section>

        <section class="sei-card">
          <header class="sei-card__head">
            <h2>视场角 · FovSeiInfo</h2>
            <span class="sei-source-chip" :class="`is-${fovSourceTone}`">{{ fovSource }}</span>
          </header>
          <dl class="sei-kv">
            <div>
              <dt>水平 FOV</dt>
              <dd>{{ deg(sei?.hFovDeg, 2) }}</dd>
            </div>
            <div>
              <dt>垂直 FOV</dt>
              <dd>{{ deg(sei?.vFovDeg, 2) }}</dd>
            </div>
            <div>
              <dt>相机倍率</dt>
              <dd>{{ num(sei?.zoomFactor, 2) }}x</dd>
            </div>
            <div>
              <dt>焦距参数</dt>
              <dd>{{ num(sei?.curActualFocalLength, 2) }}</dd>
            </div>
            <div>
              <dt>FOV 水平 / 垂直</dt>
              <dd>{{ num(sei?.fovHorizontal, 1) }} / {{ num(sei?.fovVertical, 1) }}</dd>
            </div>
            <div>
              <dt>会话 FOV</dt>
              <dd>{{ deg(session?.hFovDeg, 1) }} × {{ deg(session?.vFovDeg, 1) }}</dd>
            </div>
          </dl>
        </section>

        <section class="sei-card">
          <header class="sei-card__head">
            <h2>OSD 对照</h2>
            <span class="sei-state-chip is-osd">约 2 秒一更</span>
          </header>
          <dl class="sei-kv">
            <div>
              <dt>飞机位置</dt>
              <dd class="is-compact">
                {{ num(osd?.location?.latitude, 6) }}, {{ num(osd?.location?.longitude, 6) }}
              </dd>
            </div>
            <div>
              <dt>相对高度</dt>
              <dd>{{ meters(osd?.location?.height) }}</dd>
            </div>
            <div>
              <dt>海拔高度</dt>
              <dd>{{ meters(osd?.location?.elevation) }}</dd>
            </div>
            <div>
              <dt>姿态</dt>
              <dd>
                {{ deg(osd?.attitude?.heading) }} / {{ deg(osd?.attitude?.pitch) }} /
                {{ deg(osd?.attitude?.roll) }}
              </dd>
            </div>
            <div>
              <dt>云台</dt>
              <dd>
                {{ deg(osd?.gimbal?.yaw) }} / {{ deg(osd?.gimbal?.pitch) }} /
                {{ deg(osd?.gimbal?.roll) }}
              </dd>
            </div>
            <div>
              <dt>电量</dt>
              <dd>
                {{ num(osd?.battery?.capacityPercent, 0) }}% ·
                余 {{ num(osd?.battery?.remainFlightTime, 0) }} 分
              </dd>
            </div>
            <div>
              <dt>速度</dt>
              <dd>
                {{ num(osd?.speed?.horizontal, 1) }} / {{ num(osd?.speed?.vertical, 1) }} m/s
              </dd>
            </div>
            <div>
              <dt>机场坐标</dt>
              <dd class="is-compact">
                {{ num(osd?.dock?.latitude, 6) }}, {{ num(osd?.dock?.longitude, 6) }}
              </dd>
            </div>
          </dl>
        </section>
      </aside>
    </div>
  </div>
</template>

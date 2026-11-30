<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import {
  deleteMediaFiles,
  fetchMediaDevices,
  fetchMediaDownloadUrl,
  fetchMediaFiles,
  type MediaDeviceOption,
  type MediaItem,
} from '../api/media'

type TypeFilter = 'all' | 'photo' | 'video'

const TYPE_TABS: Array<{ key: TypeFilter; label: string }> = [
  { key: 'all', label: '全部' },
  { key: 'photo', label: '图片' },
  { key: 'video', label: '视频' },
]

const PAGE_SIZE = 12

const devices = ref<MediaDeviceOption[]>([])
const deviceSn = ref('')
const fileType = ref<TypeFilter>('all')

const items = ref<MediaItem[]>([])
const total = ref(0)
const nextIndex = ref(0)
const hasMore = ref(false)
const loading = ref(true)
const loadingMore = ref(false)
const refreshing = ref(false)
const deleting = ref(false)
const errorText = ref('')
const notice = ref('')

const urls = reactive<Record<number, string>>({})
const urlErrors = reactive<Record<number, string>>({})
const pendingUrls = new Set<number>()

const selectedIds = ref<number[]>([])
const previewItem = ref<MediaItem | null>(null)

const previewUrl = computed(() => {
  const item = previewItem.value
  return item ? urls[item.fileId] ?? '' : ''
})

const selectedCount = computed(() => selectedIds.value.length)
const allSelected = computed(
  () => items.value.length > 0 && items.value.every((item) => selectedIds.value.includes(item.fileId)),
)
const onlineDevices = computed(() => devices.value.filter((device) => device.online).length)

let disposePreviewKey: (() => void) | null = null

function showNotice(message: string) {
  notice.value = message
  window.setTimeout(() => {
    if (notice.value === message) {
      notice.value = ''
    }
  }, 4200)
}

function mediaDeviceLabel(device: MediaDeviceOption): string {
  const category =
    device.category === 'drone' ? '飞机' : device.category === 'airport' ? '机场' : '网关'
  return `${device.name || device.sn} · ${category}${device.online ? ' · 在线' : ' · 离线'}`
}

function shortTime(value: string): string {
  if (!value) return '—'
  return value.length > 19 ? value.slice(0, 19) : value
}

function typeLabel(item: MediaItem): string {
  if (item.fileType === 'video') return '视频'
  if (item.fileType === 'photo') return '图片'
  return '其他'
}

function dimensionLabel(item: MediaItem): string {
  if (!item.width || !item.height) return '—'
  return `${item.width} × ${item.height}`
}

async function resolveUrl(item: MediaItem): Promise<void> {
  if (urls[item.fileId] || pendingUrls.has(item.fileId)) {
    return
  }
  pendingUrls.add(item.fileId)
  try {
    const response = await fetchMediaDownloadUrl(item.fileId)
    urls[item.fileId] = response.url
    delete urlErrors[item.fileId]
  } catch (error) {
    urlErrors[item.fileId] = error instanceof Error ? error.message : String(error)
  } finally {
    pendingUrls.delete(item.fileId)
  }
}

async function resolveUrls(list: MediaItem[]) {
  await Promise.all(list.map((item) => resolveUrl(item)))
}

async function loadList(reset: boolean) {
  if (reset) {
    loading.value = true
    errorText.value = ''
  } else {
    loadingMore.value = true
  }
  try {
    const startIndex = reset ? 0 : nextIndex.value
    const response = await fetchMediaFiles({
      deviceSn: deviceSn.value || undefined,
      fileType: fileType.value,
      startIndex,
      pageSize: PAGE_SIZE,
    })
    if (!response.sdkReady) {
      errorText.value = response.message || 'FlightHub SDK 尚未就绪'
    }
    const incoming = response.items ?? []
    if (reset) {
      items.value = incoming
      selectedIds.value = []
    } else {
      const known = new Set(items.value.map((item) => item.fileId))
      items.value = [...items.value, ...incoming.filter((item) => !known.has(item.fileId))]
    }
    nextIndex.value = response.nextIndex
    total.value = response.total
    hasMore.value = response.hasMore
    void resolveUrls(incoming)
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  } finally {
    loading.value = false
    loadingMore.value = false
    refreshing.value = false
  }
}

async function loadDevices() {
  try {
    const response = await fetchMediaDevices()
    devices.value = response.devices ?? []
  } catch {
    devices.value = []
  }
}

function refresh() {
  if (refreshing.value) return
  refreshing.value = true
  void loadList(true)
}

function loadMore() {
  if (loadingMore.value || !hasMore.value) return
  void loadList(false)
}

function setType(type: TypeFilter) {
  if (fileType.value === type) return
  fileType.value = type
}

function isSelected(fileId: number): boolean {
  return selectedIds.value.includes(fileId)
}

function toggleSelect(fileId: number) {
  if (isSelected(fileId)) {
    selectedIds.value = selectedIds.value.filter((id) => id !== fileId)
  } else {
    selectedIds.value = [...selectedIds.value, fileId]
  }
}

function toggleSelectAll() {
  if (allSelected.value) {
    selectedIds.value = []
  } else {
    selectedIds.value = items.value.map((item) => item.fileId)
  }
}

function openPreview(item: MediaItem) {
  previewItem.value = item
  void resolveUrl(item)
  disposePreviewKey = () => {
    window.removeEventListener('keydown', onPreviewKey)
  }
  window.addEventListener('keydown', onPreviewKey)
}

function onPreviewKey(event: KeyboardEvent) {
  if (event.key === 'Escape') {
    closePreview()
  }
}

function closePreview() {
  previewItem.value = null
  disposePreviewKey?.()
  disposePreviewKey = null
}

async function downloadItem(item: MediaItem) {
  try {
    await resolveUrl(item)
    const url = urls[item.fileId]
    if (!url) {
      throw new Error('下载地址尚未就绪')
    }
    window.open(url, '_blank', 'noopener')
    showNotice(`已请求下载 ${item.fileName}`)
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  }
}

async function removeSelected() {
  if (deleting.value || selectedIds.value.length === 0) return
  const ids = [...selectedIds.value]
  const confirmed = window.confirm(
    `确认删除选中的 ${ids.length} 个媒体文件？删除后不可恢复。`,
  )
  if (!confirmed) return
  deleting.value = true
  errorText.value = ''
  try {
    const response = await deleteMediaFiles(ids)
    for (const id of ids) {
      delete urls[id]
      delete urlErrors[id]
    }
    if (previewItem.value && ids.includes(previewItem.value.fileId)) {
      closePreview()
    }
    selectedIds.value = []
    showNotice(response.message || `已删除 ${ids.length} 个文件`)
    await loadList(true)
  } catch (error) {
    errorText.value = error instanceof Error ? error.message : String(error)
  } finally {
    deleting.value = false
  }
}

watch(deviceSn, () => {
  void loadList(true)
})

watch(fileType, () => {
  void loadList(true)
})

onMounted(() => {
  void loadDevices()
  void loadList(true)
})
</script>

<template>
  <section class="media-page">
    <header class="dashboard-head">
      <div>
        <p class="module-page__eyebrow">MEDIA / LIBRARY</p>
        <h1 class="module-page__title">媒体库</h1>
        <p class="dashboard-head__sub">
          航拍照片与视频由 FlightHub SDK 媒体服务提供，支持按设备与类型筛选、游标翻页、预览、下载与批量删除
        </p>
      </div>
      <div class="dashboard-head__actions">
        <span class="media-counter">
          共 {{ total }} 个文件 · 已加载 {{ items.length }}
        </span>
        <button class="refresh-button" type="button" :disabled="refreshing" @click="refresh">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9">
            <path d="M20 11a8 8 0 1 0-2.3 5.7" />
            <path d="M20 4v7h-7" />
          </svg>
          {{ refreshing ? '刷新中' : '刷新' }}
        </button>
      </div>
    </header>

    <div class="media-toolbar">
      <div class="media-filters">
        <label class="media-filter">
          <span>设备</span>
          <select v-model="deviceSn">
            <option value="">全部设备（在线 {{ onlineDevices }}）</option>
            <option v-for="device in devices" :key="device.sn" :value="device.sn">
              {{ mediaDeviceLabel(device) }}
            </option>
          </select>
        </label>
        <div class="media-tabs" role="tablist" aria-label="媒体类型">
          <button v-for="tab in TYPE_TABS" :key="tab.key" type="button" role="tab"
            :aria-selected="fileType === tab.key" :class="{ 'is-active': fileType === tab.key }"
            @click="setType(tab.key)">
            {{ tab.label }}
          </button>
        </div>
      </div>

      <div class="media-batch">
        <button type="button" class="media-batch__select" :disabled="items.length === 0"
          @click="toggleSelectAll">
          {{ allSelected ? '取消全选' : '全选已加载' }}
        </button>
        <button type="button" class="media-batch__delete"
          :disabled="selectedCount === 0 || deleting" @click="removeSelected">
          {{ deleting ? '删除中…' : `批量删除${selectedCount ? ` (${selectedCount})` : ''}` }}
        </button>
      </div>
    </div>

    <p v-if="notice" class="media-notice">{{ notice }}</p>
    <div v-if="errorText" class="dashboard-alert">
      <strong>媒体库操作失败</strong>
      <span>{{ errorText }}</span>
    </div>

    <div v-if="loading" class="dashboard-loading">
      <span class="dashboard-loading__spinner"></span>
      <div>
        <strong>正在读取媒体文件</strong>
        <p>列表、下载地址与删除均由 FlightHub SDK 媒体服务完成。</p>
      </div>
    </div>

    <div v-else-if="items.length === 0" class="media-empty">
      <div class="media-empty__icon">▣</div>
      <strong>当前筛选条件下没有媒体文件</strong>
      <p>可切换设备或类型；设备上传媒体后会由 SDK 自动出现在此处。</p>
    </div>

    <template v-else>
      <div class="media-grid">
        <article v-for="item in items" :key="item.fileId" class="media-card"
          :class="{ 'is-selected': isSelected(item.fileId) }">
          <label class="media-card__check" @click.stop>
            <input type="checkbox" :checked="isSelected(item.fileId)"
              @change="toggleSelect(item.fileId)" />
          </label>
          <span class="media-card__type" :class="`is-${item.fileType}`">{{ typeLabel(item) }}</span>

          <button type="button" class="media-card__thumb" @click="openPreview(item)">
            <img v-if="item.fileType !== 'video' && urls[item.fileId]" :src="urls[item.fileId]"
              :alt="item.fileName" loading="lazy" />
            <video v-else-if="item.fileType === 'video' && urls[item.fileId]" :src="urls[item.fileId]"
              muted playsinline preload="metadata"></video>
            <span v-else class="media-card__placeholder">
              {{ urlErrors[item.fileId] ? '预览不可用' : '加载中…' }}
            </span>
            <span v-if="item.fileType === 'video'" class="media-card__play">▶</span>
          </button>

          <div class="media-card__body">
            <p class="media-card__name" :title="item.fileName">{{ item.fileName }}.{{ item.suffix }}</p>
            <p class="media-card__meta">
              <span>{{ shortTime(item.createdAt) }}</span>
              <span>{{ item.sizeLabel }}</span>
            </p>
            <p class="media-card__meta">
              <span>{{ dimensionLabel(item) }}</span>
              <span>{{ item.deviceSn || '—' }}</span>
            </p>
          </div>

          <div class="media-card__actions">
            <button type="button" @click="openPreview(item)">预览</button>
            <button type="button" @click="downloadItem(item)">下载</button>
          </div>
        </article>
      </div>

      <div class="media-footer">
        <span>已加载 {{ items.length }} / {{ total }} 个文件</span>
        <button v-if="hasMore" type="button" class="media-more" :disabled="loadingMore"
          @click="loadMore">
          {{ loadingMore ? '加载中…' : '加载更多（游标翻页）' }}
        </button>
        <span v-else class="media-footer__end">已到达最后一页</span>
      </div>
    </template>

    <div v-if="previewItem" class="media-modal" @click.self="closePreview">
      <div class="media-modal__dialog" role="dialog" aria-modal="true">
        <header class="media-modal__head">
          <div>
            <h2>{{ previewItem.fileName }}.{{ previewItem.suffix }}</h2>
            <p>
              {{ typeLabel(previewItem) }} · {{ previewItem.sizeLabel }} ·
              {{ dimensionLabel(previewItem) }} · {{ shortTime(previewItem.createdAt) }}
            </p>
          </div>
          <button type="button" class="media-modal__close" aria-label="关闭预览"
            @click="closePreview">×</button>
        </header>

        <div class="media-modal__stage">
          <img v-if="previewItem.fileType !== 'video' && previewUrl" :src="previewUrl"
            :alt="previewItem.fileName" />
          <video v-else-if="previewItem.fileType === 'video' && previewUrl" :src="previewUrl"
            controls autoplay playsinline></video>
          <div v-else class="media-modal__loading">
            {{ urlErrors[previewItem.fileId] || '正在获取预签名地址…' }}
          </div>
        </div>

        <footer class="media-modal__foot">
          <dl>
            <div>
              <dt>设备 SN</dt>
              <dd>{{ previewItem.deviceSn || '—' }}</dd>
            </div>
            <div>
              <dt>飞行任务</dt>
              <dd>{{ previewItem.flightId || '—' }}</dd>
            </div>
            <div>
              <dt>对象存储 Key</dt>
              <dd class="media-modal__key">{{ previewItem.objectKey || '—' }}</dd>
            </div>
          </dl>
          <div class="media-modal__actions">
            <button type="button" class="media-btn media-btn--ghost"
              @click="downloadItem(previewItem)">下载</button>
            <button type="button" class="media-btn media-btn--danger"
              @click="toggleSelect(previewItem.fileId); closePreview()">
              {{ isSelected(previewItem.fileId) ? '取消选择' : '加入批量删除' }}
            </button>
          </div>
        </footer>
      </div>
    </div>
  </section>
</template>

<style scoped>
.media-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.media-counter {
  color: var(--muted);
  font-size: 12.5px;
}

.media-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  padding: 12px 16px;
  border: 1px solid rgba(148, 163, 184, 0.28);
  border-radius: 14px;
  background: rgba(255, 255, 255, 0.86);
  box-shadow: 0 10px 26px rgba(15, 23, 42, 0.05);
}

.media-filters {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
}

.media-filter {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--muted);
}

.media-filter select {
  min-width: 230px;
  max-width: 320px;
  padding: 7px 10px;
  border: 1px solid rgba(148, 163, 184, 0.42);
  border-radius: 9px;
  background: #fff;
  color: var(--text);
  font: inherit;
  font-size: 12.5px;
}

.media-tabs {
  display: inline-flex;
  padding: 3px;
  border-radius: 10px;
  background: rgba(148, 163, 184, 0.14);
}

.media-tabs button {
  padding: 6px 14px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--muted);
  font: inherit;
  font-size: 12.5px;
  cursor: pointer;
}

.media-tabs button.is-active {
  background: #fff;
  color: var(--accent-strong);
  font-weight: 600;
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.08);
}

.media-batch {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.media-batch__select,
.media-batch__delete {
  padding: 7px 12px;
  border-radius: 9px;
  font: inherit;
  font-size: 12.5px;
  cursor: pointer;
}

.media-batch__select {
  border: 1px solid rgba(148, 163, 184, 0.42);
  background: #fff;
  color: var(--text);
}

.media-batch__delete {
  border: 1px solid rgba(220, 38, 38, 0.34);
  background: rgba(254, 226, 226, 0.7);
  color: #b91c1c;
  font-weight: 600;
}

.media-batch__delete:disabled,
.media-batch__select:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.media-notice {
  margin: 0;
  padding: 9px 14px;
  border: 1px solid rgba(16, 185, 129, 0.3);
  border-radius: 10px;
  background: rgba(209, 250, 229, 0.7);
  color: #047857;
  font-size: 12.5px;
}

.media-empty {
  display: grid;
  place-items: center;
  gap: 6px;
  padding: 60px 20px;
  border: 1px dashed rgba(148, 163, 184, 0.42);
  border-radius: 16px;
  background: rgba(255, 255, 255, 0.6);
  text-align: center;
  color: var(--muted);
}

.media-empty strong {
  color: var(--text);
  font-size: 14px;
}

.media-empty p {
  margin: 0;
  font-size: 12.5px;
}

.media-empty__icon {
  display: grid;
  place-items: center;
  width: 46px;
  height: 46px;
  border-radius: 14px;
  background: linear-gradient(135deg, rgba(34, 211, 238, 0.18), rgba(99, 102, 241, 0.18));
  color: var(--accent-strong);
  font-size: 22px;
}

.media-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(228px, 1fr));
  gap: 14px;
}

.media-card {
  position: relative;
  display: flex;
  flex-direction: column;
  border: 1px solid rgba(148, 163, 184, 0.28);
  border-radius: 14px;
  background: #fff;
  overflow: hidden;
  transition: border-color 0.18s ease, box-shadow 0.18s ease, transform 0.18s ease;
}

.media-card:hover {
  transform: translateY(-2px);
  box-shadow: 0 16px 30px rgba(15, 23, 42, 0.09);
}

.media-card.is-selected {
  border-color: var(--accent-strong);
  box-shadow: 0 0 0 2px rgba(8, 145, 178, 0.18);
}

.media-card__check {
  position: absolute;
  top: 9px;
  left: 9px;
  z-index: 2;
  display: grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border-radius: 7px;
  background: rgba(255, 255, 255, 0.9);
  box-shadow: 0 2px 8px rgba(15, 23, 42, 0.16);
  cursor: pointer;
}

.media-card__check input {
  width: 15px;
  height: 15px;
  accent-color: var(--accent-strong);
  cursor: pointer;
}

.media-card__type {
  position: absolute;
  top: 9px;
  right: 9px;
  z-index: 2;
  padding: 3px 8px;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.72);
  color: #f8fafc;
  font-size: 10px;
}

.media-card__type.is-photo {
  background: rgba(8, 145, 178, 0.86);
}

.media-card__type.is-video {
  background: rgba(79, 70, 229, 0.86);
}

.media-card__thumb {
  position: relative;
  display: block;
  width: 100%;
  aspect-ratio: 4 / 3;
  padding: 0;
  border: 0;
  background: #0f172a;
  cursor: zoom-in;
  overflow: hidden;
}

.media-card__thumb img,
.media-card__thumb video {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.media-card__placeholder {
  display: grid;
  place-items: center;
  height: 100%;
  color: #94a3b8;
  font-size: 12px;
}

.media-card__play {
  position: absolute;
  top: 50%;
  left: 50%;
  transform: translate(-50%, -50%);
  display: grid;
  place-items: center;
  width: 46px;
  height: 46px;
  border-radius: 50%;
  background: rgba(15, 23, 42, 0.62);
  color: #fff;
  font-size: 17px;
  pointer-events: none;
}

.media-card__body {
  padding: 10px 12px 6px;
}

.media-card__name {
  margin: 0 0 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.media-card__meta {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  margin: 0 0 3px;
  color: var(--muted);
  font-size: 11px;
}

.media-card__meta span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.media-card__actions {
  display: flex;
  gap: 8px;
  padding: 8px 12px 12px;
}

.media-card__actions button {
  flex: 1;
  padding: 6px 0;
  border: 1px solid rgba(148, 163, 184, 0.36);
  border-radius: 8px;
  background: rgba(248, 250, 252, 0.9);
  color: var(--text);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.media-card__actions button:hover {
  border-color: var(--accent);
  color: var(--accent-strong);
}

.media-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 4px 2px 12px;
  color: var(--muted);
  font-size: 12.5px;
}

.media-more {
  padding: 8px 18px;
  border: 0;
  border-radius: 10px;
  background: linear-gradient(135deg, var(--accent-strong), var(--accent-2));
  color: #fff;
  font: inherit;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.media-more:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.media-footer__end {
  color: #94a3b8;
}

.media-modal {
  position: fixed;
  inset: 0;
  z-index: 80;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(2, 6, 23, 0.66);
  backdrop-filter: blur(4px);
}

.media-modal__dialog {
  display: flex;
  flex-direction: column;
  width: min(980px, 100%);
  max-height: calc(100vh - 48px);
  border-radius: 18px;
  background: #fff;
  overflow: hidden;
  box-shadow: 0 30px 70px rgba(2, 6, 23, 0.4);
}

.media-modal__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 18px;
  border-bottom: 1px solid rgba(148, 163, 184, 0.24);
}

.media-modal__head h2 {
  margin: 0;
  font-size: 15px;
  color: var(--text);
}

.media-modal__head p {
  margin: 4px 0 0;
  color: var(--muted);
  font-size: 12px;
}

.media-modal__close {
  flex: none;
  width: 30px;
  height: 30px;
  border: 0;
  border-radius: 8px;
  background: rgba(148, 163, 184, 0.14);
  color: var(--muted);
  font-size: 20px;
  line-height: 1;
  cursor: pointer;
}

.media-modal__close:hover {
  background: rgba(148, 163, 184, 0.26);
  color: var(--text);
}

.media-modal__stage {
  flex: 1;
  min-height: 0;
  display: grid;
  place-items: center;
  padding: 16px;
  background: #0b1220;
}

.media-modal__stage img,
.media-modal__stage video {
  max-width: 100%;
  max-height: calc(100vh - 280px);
  border-radius: 10px;
}

.media-modal__loading {
  color: #94a3b8;
  font-size: 13px;
}

.media-modal__foot {
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
  padding: 14px 18px;
  border-top: 1px solid rgba(148, 163, 184, 0.24);
}

.media-modal__foot dl {
  display: flex;
  gap: 26px;
  flex-wrap: wrap;
  margin: 0;
}

.media-modal__foot dt {
  color: var(--muted);
  font-size: 11px;
}

.media-modal__foot dd {
  margin: 3px 0 0;
  color: var(--text);
  font-size: 12.5px;
}

.media-modal__key {
  max-width: 380px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 11.5px !important;
}

.media-modal__actions {
  display: inline-flex;
  gap: 8px;
}

.media-btn {
  padding: 8px 16px;
  border-radius: 9px;
  font: inherit;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.media-btn--ghost {
  border: 1px solid rgba(148, 163, 184, 0.42);
  background: #fff;
  color: var(--text);
}

.media-btn--danger {
  border: 1px solid rgba(220, 38, 38, 0.3);
  background: rgba(254, 226, 226, 0.75);
  color: #b91c1c;
}

@media (max-width: 720px) {
  .media-toolbar {
    align-items: stretch;
    flex-direction: column;
  }

  .media-filter select {
    min-width: 0;
    flex: 1;
  }

  .media-grid {
    grid-template-columns: repeat(auto-fill, minmax(160px, 1fr));
  }

  .media-modal {
    padding: 10px;
  }
}
</style>

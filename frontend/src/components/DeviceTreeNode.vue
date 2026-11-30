<script setup lang="ts">
import { computed, ref } from 'vue'
import type { DeviceCategory, TopologyNode } from '../api/devices'

const props = defineProps<{
  node: TopologyNode
  selectedSn: string | null
  depth?: number
}>()

const emit = defineEmits<{
  (event: 'select', sn: string): void
}>()

const depth = computed(() => props.depth ?? 0)
const expanded = ref(true)
const hasChildren = computed(() => props.node.children.length > 0)
const active = computed(() => props.selectedSn === props.node.sn)

const categoryLabel = computed(() => categoryText(props.node.category))
function categoryText(category: DeviceCategory): string {
  if (category === 'airport') return '机场'
  if (category === 'drone') return '飞机'
  if (category === 'gateway') return '网关'
  return '设备'
}

function select() {
  emit('select', props.node.sn)
  if (hasChildren.value) {
    expanded.value = true
  }
}

function toggle() {
  expanded.value = !expanded.value
}
</script>

<template>
  <li class="topo-node">
    <div
      class="topo-node__row"
      :class="{
        'is-active': active,
        'is-offline': !node.online,
        [`topo-node__row--${node.category}`]: true,
      }"
      :style="{ '--topo-depth': depth }"
      @click="select"
    >
      <button
        v-if="hasChildren"
        class="topo-node__toggle"
        type="button"
        :aria-label="expanded ? '收起子设备' : '展开子设备'"
        @click.stop="toggle"
      >
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2">
          <path d="M9 6l6 6-6 6" :class="{ 'is-open': expanded }" />
        </svg>
      </button>
      <span v-else class="topo-node__toggle topo-node__toggle--leaf"></span>

      <span class="topo-node__icon" :class="`topo-node__icon--${node.category}`" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7">
          <g v-if="node.category === 'airport'">
            <circle cx="12" cy="12" r="8.2" />
            <path d="M9 8.2v7.6M15 8.2v7.6M9 12h6" />
          </g>
          <g v-else-if="node.category === 'drone'">
            <circle cx="4.8" cy="4.8" r="1.7" />
            <circle cx="19.2" cy="4.8" r="1.7" />
            <circle cx="4.8" cy="19.2" r="1.7" />
            <circle cx="19.2" cy="19.2" r="1.7" />
            <rect x="8.6" y="9.6" width="6.8" height="4.8" rx="1.6" />
            <path d="M5.6 5.6l3 3M18.4 5.6l-3 3M5.6 18.4l3-3M18.4 18.4l-3-3" />
          </g>
          <g v-else>
            <rect x="4" y="8" width="16" height="8" rx="2" />
            <path d="M8 12h8M12 9.6v4.8" />
          </g>
        </svg>
      </span>

      <span class="topo-node__body">
        <span class="topo-node__title">
          <strong>{{ node.name }}</strong>
          <span class="topo-node__tag" :class="`topo-node__tag--${node.category}`">
            {{ categoryLabel }}
          </span>
          <span v-if="hasChildren" class="topo-node__count">{{ node.children.length }}</span>
        </span>
        <span class="topo-node__meta">
          <span class="topo-node__dot" :class="node.online ? 'is-online' : 'is-offline'"></span>
          <span>{{ node.online ? '在线' : '离线' }}</span>
          <span class="topo-node__sn">{{ node.sn }}</span>
          <span v-if="node.modelKey" class="topo-node__model">{{ node.modelKey }}</span>
        </span>
      </span>
    </div>

    <ul v-if="hasChildren && expanded" class="topo-node__children">
      <DeviceTreeNode
        v-for="child in node.children"
        :key="child.sn"
        :node="child"
        :selected-sn="selectedSn"
        :depth="depth + 1"
        @select="emit('select', $event)"
      />
    </ul>
  </li>
</template>

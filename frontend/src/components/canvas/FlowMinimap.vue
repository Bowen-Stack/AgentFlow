<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from 'vue'
import type { FlowNodeLike } from '@/dsl/flow-convert'

/** 画布缩略图：纯 SVG 实现，不依赖外部包。
 * 显示节点分布与当前视口；点击或拖动可把视口移到对应位置。 */

defineOptions({ name: 'FlowMinimap' })

const props = defineProps<{
  nodes: FlowNodeLike[]
  viewport: { x: number; y: number; zoom: number }
  paneWidth: number
  paneHeight: number
  selectedIds?: string[]
}>()

const emit = defineEmits<{ navigate: [point: { x: number; y: number }] }>()

const WIDTH = 168
const HEIGHT = 112
const PAD = 10
const NODE_W = 196
const NODE_H = 112

const bounds = computed(() => {
  const list = props.nodes
  if (!list.length) return { minX: 0, minY: 0, width: 1, height: 1 }
  let minX = Infinity
  let minY = Infinity
  let maxX = -Infinity
  let maxY = -Infinity
  for (const n of list) {
    minX = Math.min(minX, n.position.x)
    minY = Math.min(minY, n.position.y)
    maxX = Math.max(maxX, n.position.x + NODE_W)
    maxY = Math.max(maxY, n.position.y + NODE_H)
  }
  // 把当前可见视口也纳入范围，缩略图上的视口框才不会跑出画布
  const zoom = props.viewport.zoom || 1
  const paneW = props.paneWidth || 960
  const paneH = props.paneHeight || 600
  const visible = {
    x: -props.viewport.x / zoom,
    y: -props.viewport.y / zoom,
    w: paneW / zoom,
    h: paneH / zoom,
  }
  minX = Math.min(minX, visible.x)
  minY = Math.min(minY, visible.y)
  maxX = Math.max(maxX, visible.x + visible.w)
  maxY = Math.max(maxY, visible.y + visible.h)
  return { minX, minY, width: Math.max(1, maxX - minX), height: Math.max(1, maxY - minY) }
})

const scale = computed(() =>
  Math.min((WIDTH - PAD * 2) / bounds.value.width, (HEIGHT - PAD * 2) / bounds.value.height),
)

function toMini(x: number, y: number): { x: number; y: number } {
  return {
    x: PAD + (x - bounds.value.minX) * scale.value,
    y: PAD + (y - bounds.value.minY) * scale.value,
  }
}

function toFlow(miniX: number, miniY: number): { x: number; y: number } {
  return {
    x: (miniX - PAD) / scale.value + bounds.value.minX,
    y: (miniY - PAD) / scale.value + bounds.value.minY,
  }
}

const nodeRects = computed(() =>
  props.nodes.map((n) => {
    const p = toMini(n.position.x, n.position.y)
    return {
      id: n.id,
      x: p.x,
      y: p.y,
      width: Math.max(3, NODE_W * scale.value),
      height: Math.max(2, NODE_H * scale.value),
      selected: props.selectedIds?.includes(n.id) ?? false,
    }
  }),
)

const viewportRect = computed(() => {
  const zoom = props.viewport.zoom || 1
  const paneW = props.paneWidth || 960
  const paneH = props.paneHeight || 600
  const topLeft = toMini(-props.viewport.x / zoom, -props.viewport.y / zoom)
  return {
    x: topLeft.x,
    y: topLeft.y,
    width: Math.max(4, (paneW / zoom) * scale.value),
    height: Math.max(4, (paneH / zoom) * scale.value),
  }
})

const svgRef = ref<SVGSVGElement | null>(null)
let dragging = false

function pointFromEvent(event: PointerEvent | MouseEvent): { x: number; y: number } {
  const el = svgRef.value
  const rect = el?.getBoundingClientRect?.() ?? { left: 0, top: 0, width: WIDTH, height: HEIGHT }
  const sx = rect.width ? (event.clientX - rect.left) * (WIDTH / rect.width) : event.clientX
  const sy = rect.height ? (event.clientY - rect.top) * (HEIGHT / rect.height) : event.clientY
  return toFlow(sx, sy)
}

function navigate(event: PointerEvent | MouseEvent): void {
  emit('navigate', pointFromEvent(event))
}

function onPointerDown(event: PointerEvent): void {
  dragging = true
  try {
    svgRef.value?.setPointerCapture?.(event.pointerId)
  } catch {
    // jsdom / 旧浏览器不支持 pointer capture 时退化为单击导航
  }
  navigate(event)
}

function onPointerMove(event: PointerEvent): void {
  if (!dragging) return
  navigate(event)
}

function onPointerUp(event: PointerEvent): void {
  dragging = false
  try {
    svgRef.value?.releasePointerCapture?.(event.pointerId)
  } catch {
    // 同上
  }
}

onBeforeUnmount(() => {
  dragging = false
})
</script>

<template>
  <div
    class="af-minimap"
    role="img"
    aria-label="画布缩略图导航"
  >
    <svg
      ref="svgRef"
      :viewBox="`0 0 ${WIDTH} ${HEIGHT}`"
      class="af-minimap__svg"
      @pointerdown="onPointerDown"
      @pointermove="onPointerMove"
      @pointerup="onPointerUp"
      @pointercancel="onPointerUp"
    >
      <rect
        x="0"
        y="0"
        :width="WIDTH"
        :height="HEIGHT"
        class="af-minimap__bg"
      />
      <rect
        v-for="r in nodeRects"
        :key="r.id"
        :x="r.x"
        :y="r.y"
        :width="r.width"
        :height="r.height"
        rx="1"
        class="af-minimap__node"
        :class="{ 'af-minimap__node--selected': r.selected }"
      />
      <rect
        :x="viewportRect.x"
        :y="viewportRect.y"
        :width="viewportRect.width"
        :height="viewportRect.height"
        class="af-minimap__viewport"
      />
    </svg>
  </div>
</template>

<style scoped>
.af-minimap {
  position: absolute;
  right: 12px;
  bottom: 12px;
  z-index: 4;
  border: 1px solid var(--af-border-strong);
  border-radius: var(--af-radius);
  background: var(--af-panel);
  box-shadow: var(--af-shadow);
  overflow: hidden;
}

.af-minimap__svg {
  display: block;
  width: 168px;
  height: 112px;
  cursor: crosshair;
  touch-action: none;
}

.af-minimap__bg {
  fill: var(--af-bg);
}

.af-minimap__node {
  fill: var(--af-neutral);
  opacity: 0.75;
}

.af-minimap__node--selected {
  fill: var(--af-accent);
  opacity: 1;
}

.af-minimap__viewport {
  fill: var(--af-accent-dim);
  stroke: var(--af-accent);
  stroke-width: 1.2;
  pointer-events: none;
}
</style>
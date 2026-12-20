import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import FlowMinimap from '@/components/canvas/FlowMinimap.vue'
import type { FlowNodeLike } from '@/dsl/flow-convert'

function nodes(count: number): FlowNodeLike[] {
  return Array.from({ length: count }, (_, i) => ({
    id: `n${i}`,
    position: { x: i * 260, y: (i % 2) * 160 },
    data: { nodeType: 'llm', label: `n${i}`, config: {} },
  }))
}

describe('画布缩略图', () => {
  it('为每个节点画一个缩略矩形，并画出当前视口框', () => {
    const wrapper = mount(FlowMinimap, {
      props: {
        nodes: nodes(4),
        viewport: { x: 0, y: 0, zoom: 1 },
        paneWidth: 800,
        paneHeight: 600,
        selectedIds: ['n1'],
      },
    })
    expect(wrapper.findAll('.af-minimap__node')).toHaveLength(4)
    expect(wrapper.findAll('.af-minimap__node--selected')).toHaveLength(1)
    expect(wrapper.find('.af-minimap__viewport').exists()).toBe(true)
  })

  it('点击缩略图把点击位置换算成画布坐标并发出 navigate', async () => {
    const wrapper = mount(FlowMinimap, {
      props: {
        nodes: nodes(2),
        viewport: { x: 0, y: 0, zoom: 1 },
        paneWidth: 400,
        paneHeight: 300,
      },
    })
    const svg = wrapper.find('svg')
    // jsdom 里 getBoundingClientRect 全为 0，按 168×112 的 viewBox 直接换算
    await svg.trigger('pointerdown', { clientX: 84, clientY: 56, pointerId: 1 })
    expect(wrapper.emitted('navigate')).toBeTruthy()
    const point = wrapper.emitted('navigate')![0][0] as { x: number; y: number }
    expect(Number.isFinite(point.x)).toBe(true)
    expect(Number.isFinite(point.y)).toBe(true)
  })
})
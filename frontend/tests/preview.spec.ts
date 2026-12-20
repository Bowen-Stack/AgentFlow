import { describe, expect, it } from 'vitest'
import { previewBlockReason } from '@/dsl/preview'

describe('单节点试跑前置约束', () => {
  it('普通节点（无上游禁用结构）可以试跑', () => {
    expect(previewBlockReason({ nodeType: 'llm', ancestorTypes: ['start', 'transform'] })).toBeNull()
    expect(previewBlockReason({ nodeType: 'tool' })).toBeNull()
  })

  it('循环 / 并行 / 审批 / 起止节点禁用并给出原因', () => {
    for (const type of ['start', 'end', 'loop', 'parallel', 'human_gate']) {
      const reason = previewBlockReason({ nodeType: type })
      expect(reason, type).toBeTruthy()
    }
    expect(previewBlockReason({ nodeType: 'loop' })).toContain('循环')
    expect(previewBlockReason({ nodeType: 'parallel' })).toContain('并行')
    expect(previewBlockReason({ nodeType: 'human_gate' })).toContain('审批')
  })

  it('子图内的节点禁用试跑', () => {
    expect(previewBlockReason({ nodeType: 'llm', inSubgraph: true })).toContain('子图')
  })

  it('上游含循环 / 并行 / 审批节点时禁用试跑', () => {
    const reason = previewBlockReason({ nodeType: 'llm', ancestorTypes: ['start', 'parallel'] })
    expect(reason).toContain('上游包含并行节点')
    expect(previewBlockReason({ nodeType: 'llm', ancestorTypes: ['loop'] })).toContain('循环')
    expect(previewBlockReason({ nodeType: 'llm', ancestorTypes: ['human_gate'] })).toContain('人工审批')
  })
})
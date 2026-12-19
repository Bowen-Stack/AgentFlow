import { describe, expect, it } from 'vitest'
import { connectionProblem, edgeMissingBranch, nodeRequiresBranch } from '@/dsl/connection'
import type { FlowEdgeLike, FlowNodeLike } from '@/dsl/flow-convert'
import type { NodeType } from '@/dsl/types'

function node(id: string, nodeType: NodeType): FlowNodeLike {
  return {
    id,
    type: 'af',
    position: { x: 0, y: 0 },
    data: { nodeType, label: id, config: {} },
  }
}

function edge(from: string, to: string): FlowEdgeLike {
  return { id: `${from}->${to}`, source: from, target: to }
}

const graph = [node('start', 'start'), node('a', 'llm'), node('end', 'end')]

describe('落线前即时校验', () => {
  it('正常连线放行', () => {
    expect(connectionProblem(graph, [], { source: 'start', target: 'a' })).toBeNull()
  })

  it('拒绝自连', () => {
    expect(connectionProblem(graph, [], { source: 'a', target: 'a' })).toContain('不能连到自己')
  })

  it('end 不能再往外连', () => {
    expect(connectionProblem(graph, [], { source: 'end', target: 'a' })).toContain('收口')
  })

  it('start 不能作为终点，子图给出对应说明', () => {
    expect(connectionProblem(graph, [], { source: 'a', target: 'start' })).toContain('入口')
    expect(connectionProblem(graph, [], { source: 'a', target: 'start' }, true)).toContain('子图')
  })

  it('重复连线在落线时就提示', () => {
    expect(connectionProblem(graph, [edge('start', 'a')], { source: 'start', target: 'a' })).toContain('已经存在')
  })

  it('端点不在当前画布时提示', () => {
    expect(connectionProblem(graph, [], { source: 'a', target: 'missing' })).toContain('当前画布')
  })

  it('分支节点可以连到同一目标的不同分支，但非分支节点仍按 source→target 去重', () => {
    const nodes = [node('start', 'start'), node('gate', 'condition'), node('end', 'end')]
    const existing: FlowEdgeLike[] = [
      { id: 'gate->end#yes', source: 'gate', target: 'end', label: 'yes' },
    ]
    expect(nodeRequiresBranch(nodes[1])).toBe(true)
    expect(connectionProblem(nodes, existing, { source: 'gate', target: 'end' })).toBeNull()
    expect(connectionProblem(graph, [edge('start', 'a')], { source: 'start', target: 'a' })).toContain('已经存在')
  })

  it('识别分支节点上缺少标签的出边，普通节点不受影响', () => {
    const nodes = [
      node('gate', 'condition'),
      node('approve', 'human_gate'),
      node('llm', 'llm'),
      node('end', 'end'),
    ]
    expect(edgeMissingBranch(nodes, { id: 'gate->end', source: 'gate', target: 'end' })).toBe(true)
    expect(edgeMissingBranch(nodes, { id: 'gate->end#yes', source: 'gate', target: 'end', label: 'yes' })).toBe(false)
    expect(edgeMissingBranch(nodes, { id: 'approve->end', source: 'approve', target: 'end' })).toBe(true)
    expect(edgeMissingBranch(nodes, { id: 'llm->end', source: 'llm', target: 'end' })).toBe(false)
  })
})

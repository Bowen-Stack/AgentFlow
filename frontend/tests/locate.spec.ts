import { describe, expect, it } from 'vitest'
import {
  ancestorNodeTypes,
  issueTargetsNode,
  issuesForNode,
  resolveExecutionNodeKey,
  resolveIssueTarget,
} from '@/dsl/locate'
import type { WorkflowDsl } from '@/dsl/types'

function dsl(): WorkflowDsl {
  return {
    dslVersion: '1.0',
    variables: {},
    nodes: [
      { key: 'start', type: 'start', config: {} },
      {
        key: 'loop_1',
        type: 'loop',
        config: {
          itemsExpression: 'vars.items',
          body: {
            nodes: [
              { key: 'body_step', type: 'transform', config: { mappings: [] } },
              { key: 'body_end', type: 'end', config: { resultMapping: { v: '1' } } },
            ],
            edges: [{ from: 'body_step', to: 'body_end' }],
          },
        },
      },
      {
        key: 'fan',
        type: 'parallel',
        config: {
          branches: {
            kb: {
              nodes: [
                { key: 'kb_hit', type: 'retrieval', config: {} },
                { key: 'kb_end', type: 'end', config: { resultMapping: { v: '1' } } },
              ],
              edges: [{ from: 'kb_hit', to: 'kb_end' }],
            },
            crm: {
              nodes: [
                { key: 'crm_lookup', type: 'tool', config: {} },
                { key: 'crm_end', type: 'end', config: { resultMapping: { v: '1' } } },
              ],
              edges: [{ from: 'crm_lookup', to: 'crm_end' }],
            },
          },
        },
      },
      { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
    ],
    edges: [
      { from: 'start', to: 'loop_1' },
      { from: 'loop_1', to: 'fan' },
      { from: 'fan', to: 'end' },
    ],
  }
}

describe('校验问题定位', () => {
  it('根层节点问题直接返回节点', () => {
    const target = resolveIssueTarget(dsl(), { nodeKey: 'loop_1', message: 'x' })
    expect(target).toEqual({ path: [], nodeKey: 'loop_1' })
  })

  it('子图内部的问题解析出循环 / 并行路径与层内节点 key', () => {
    const loop = resolveIssueTarget(dsl(), { nodeKey: 'loop_1.body#body_end', message: 'x' })
    expect(loop.path).toEqual([{ nodeKey: 'loop_1' }])
    expect(loop.nodeKey).toBe('body_end')

    const parallel = resolveIssueTarget(dsl(), { nodeKey: 'fan.kb#kb_hit', message: 'x' })
    expect(parallel.path).toEqual([{ nodeKey: 'fan', branch: 'kb' }])
    expect(parallel.nodeKey).toBe('kb_hit')
  })

  it('连线问题保留 from / to / branch 信息', () => {
    const target = resolveIssueTarget(dsl(), {
      nodeKey: 'loop_1',
      edge: { from: 'loop_1', to: 'end' },
      message: '缺少分支标签',
    })
    expect(target.edge).toEqual({ from: 'loop_1', to: 'end' })
    expect(target.nodeKey).toBe('loop_1')
  })

  it('子图层级级问题（只有前缀没有 #）定位到子图路径', () => {
    const target = resolveIssueTarget(dsl(), { nodeKey: 'loop_1.body', message: '子图至少需要 2 个节点' })
    expect(target.path).toEqual([{ nodeKey: 'loop_1' }])
    expect(target.nodeKey).toBeUndefined()
  })
})

describe('执行节点 key 还原到画布位置', () => {
  it('根层与普通嵌套路径', () => {
    expect(resolveExecutionNodeKey(dsl(), 'end')).toEqual({ path: [], nodeKey: 'end' })
    expect(resolveExecutionNodeKey(dsl(), 'loop_1#0#body_step')).toEqual({
      path: [{ nodeKey: 'loop_1' }],
      nodeKey: 'body_step',
    })
    expect(resolveExecutionNodeKey(dsl(), 'fan#kb#kb_hit')).toEqual({
      path: [{ nodeKey: 'fan', branch: 'kb' }],
      nodeKey: 'kb_hit',
    })
  })

  it('找不到节点或分支时返回 null', () => {
    expect(resolveExecutionNodeKey(dsl(), 'missing')).toBeNull()
    expect(resolveExecutionNodeKey(dsl(), 'fan#nope#kb_hit')).toBeNull()
    expect(resolveExecutionNodeKey(dsl(), '')).toBeNull()
  })
})

describe('节点问题归属与祖先类型', () => {
  it('节点自身与子图内部问题都聚合到该节点', () => {
    expect(issueTargetsNode({ nodeKey: 'loop_1.body#body_end' }, [], 'loop_1')).toBe(true)
    expect(issueTargetsNode({ nodeKey: 'fan.kb#kb_hit' }, [], 'fan')).toBe(true)
    expect(issueTargetsNode({ nodeKey: 'fan.kb#kb_hit' }, [], 'loop_1')).toBe(false)
    expect(issueTargetsNode({ nodeKey: 'loop_1.body#body_end' }, [{ nodeKey: 'loop_1' }], 'body_end')).toBe(true)
    expect(issueTargetsNode({ nodeKey: 'loop_1' }, [{ nodeKey: 'loop_1' }], 'body_end')).toBe(false)
  })

  it('issuesForNode 只返回相关的问题', () => {
    const issues = [
      { nodeKey: 'loop_1.body#body_end', message: 'a' },
      { nodeKey: 'fan.kb#kb_hit', message: 'b' },
    ]
    expect(issuesForNode(issues, [], 'fan').map((i) => i.message)).toEqual(['b'])
  })

  it('ancestorNodeTypes 沿反向边收集所有上游节点类型', () => {
    const nodes = [
      { id: 'start', position: { x: 0, y: 0 }, data: { nodeType: 'start' as const, label: 'start', config: {} } },
      { id: 'loop', position: { x: 0, y: 0 }, data: { nodeType: 'loop' as const, label: 'loop', config: {} } },
      { id: 'llm', position: { x: 0, y: 0 }, data: { nodeType: 'llm' as const, label: 'llm', config: {} } },
      { id: 'end', position: { x: 0, y: 0 }, data: { nodeType: 'end' as const, label: 'end', config: {} } },
    ]
    const edges = [
      { id: 'e1', source: 'start', target: 'loop' },
      { id: 'e2', source: 'loop', target: 'llm' },
      { id: 'e3', source: 'llm', target: 'end' },
    ]
    expect(ancestorNodeTypes(nodes, edges, 'end')).toEqual(expect.arrayContaining(['llm', 'loop', 'start']))
    expect(ancestorNodeTypes(nodes, edges, 'start')).toEqual([])
  })
})
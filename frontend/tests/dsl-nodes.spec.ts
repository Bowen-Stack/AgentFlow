import { describe, expect, it } from 'vitest'
import { newNodeConfig } from '@/dsl/flow-convert'
import { setEdgeBranch } from '@/dsl/graph-ops'
import type { CanvasEdge } from '@/dsl/graph-ops'
import { validateDslLocal } from '@/dsl/validate'
import type { DslNode, WorkflowDsl } from '@/dsl/types'

function dsl(nodes: DslNode[], edges: WorkflowDsl['edges'] = [], vars: WorkflowDsl['variables'] = {}): WorkflowDsl {
  return { dslVersion: '1.0', variables: vars, nodes, edges }
}

describe('节点默认配置', () => {
  it('新拖出的节点能直接通过本地校验（不制造一落地就报红的节点）', () => {
    for (const type of ['condition', 'transform', 'human_gate', 'loop', 'parallel'] as const) {
      const config = newNodeConfig(type)
      expect(config, type).toBeTruthy()
    }
    const loopBody = newNodeConfig('loop').body as { nodes: DslNode[] }
    expect(loopBody.nodes.length).toBeGreaterThan(0)
    expect(Object.keys(newNodeConfig('parallel').branches as object)).toEqual(['a', 'b'])
  })

  it('新建 loop / parallel 的默认子图至少 2 个节点且通过本地校验', () => {
    for (const type of ['loop', 'parallel'] as const) {
      const root = dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: `${type}_1`, type, config: newNodeConfig(type) },
          { key: 'end', type: 'end', config: { resultMapping: { v: '1' } } },
        ],
        [
          { from: 'start', to: `${type}_1` },
          { from: `${type}_1`, to: 'end' },
        ],
      )
      expect(validateDslLocal(root)).toEqual([])
    }
    const loopBody = newNodeConfig('loop').body as {
      nodes: DslNode[]
      edges: WorkflowDsl['edges']
    }
    expect(loopBody.nodes.length).toBeGreaterThanOrEqual(2)
    expect(loopBody.edges.length).toBeGreaterThan(0)
    const branches = newNodeConfig('parallel').branches as Record<
      string,
      { nodes: DslNode[]; edges: WorkflowDsl['edges'] }
    >
    for (const branch of Object.values(branches)) {
      expect(branch.nodes.length).toBeGreaterThanOrEqual(2)
      expect(branch.edges.length).toBeGreaterThan(0)
    }
  })

  it('condition 默认带一个能命中的 case', () => {
    const cfg = newNodeConfig('condition')
    expect(cfg.cases).toEqual([{ name: 'yes', when: 'True' }])
    expect(cfg.elseBranch).toBe('default')
  })

  it('human_gate 默认按角色审批、超时驳回', () => {
    const cfg = newNodeConfig('human_gate')
    expect(cfg.approvers).toEqual({ type: 'ROLE', role: 'ADMIN' })
    expect((cfg.onTimeout as { action: string }).action).toBe('REJECT')
  })
})

describe('连线分支', () => {
  const edges: CanvasEdge[] = [{ id: 'cond->a', source: 'cond', target: 'a' }]

  it('设置分支时同步改 id，选中态仍指向这条边', () => {
    const next = setEdgeBranch(edges, 'cond->a', 'yes')
    expect(next).not.toBeNull()
    expect(next?.[0].id).toBe('cond->a#yes')
    expect(next?.[0].label).toBe('yes')
  })

  it('清空分支回到无标签状态', () => {
    const withBranch: CanvasEdge[] = [
      { id: 'cond->a#yes', source: 'cond', target: 'a', label: 'yes' },
    ]
    const next = setEdgeBranch(withBranch, 'cond->a#yes', '')
    expect(next?.[0].id).toBe('cond->a')
    expect(next?.[0].label).toBeUndefined()
  })

  it('分支名与已有边冲突时返回 null', () => {
    const dup: CanvasEdge[] = [
      { id: 'cond->a#yes', source: 'cond', target: 'a', label: 'yes' },
      { id: 'cond->b#no', source: 'cond', target: 'b', label: 'no' },
    ]
    expect(setEdgeBranch(dup, 'cond->b#no', 'yes')).toBeNull()
  })
})

describe('本地校验', () => {
  it('condition 的出边分支必须在 cases / elseBranch 内', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: 'gate', type: 'condition', config: newNodeConfig('condition') },
          { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
        ],
        [
          { from: 'start', to: 'gate' },
          { from: 'gate', to: 'end', branch: 'nope' },
        ],
      ),
    )
    expect(issues.some((i) => i.message.includes('永远不会命中'))).toBe(true)
  })

  it('非分支节点出分支边直接报错', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: 'llm_1', type: 'llm', config: { model: 'm', promptTemplate: 'p' } },
          { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
        ],
        [
          { from: 'start', to: 'llm_1' },
          { from: 'llm_1', to: 'end', branch: 'yes' },
        ],
      ),
    )
    expect(issues.some((i) => i.message.includes('只有 condition / human_gate'))).toBe(true)
  })

  it('human_gate 分支只认 approved / rejected', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: 'gate', type: 'human_gate', config: newNodeConfig('human_gate') },
          { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
        ],
        [
          { from: 'start', to: 'gate' },
          { from: 'gate', to: 'end', branch: 'ok' },
        ],
      ),
    )
    expect(issues.some((i) => i.message.includes('approved / rejected'))).toBe(true)
  })

  it('condition 缺 case / elseBranch 出边或存在无标签出边时明确报出节点与分支名', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          {
            key: 'gate',
            type: 'condition',
            config: {
              cases: [
                { name: 'high', when: 'True' },
                { name: 'low', when: 'False' },
              ],
              elseBranch: 'default',
            },
          },
          { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
        ],
        [
          { from: 'start', to: 'gate' },
          { from: 'gate', to: 'end', branch: 'high' },
          { from: 'gate', to: 'end' },
        ],
      ),
    )
    const messages = issues.map((i) => i.message)
    expect(messages.some((m) => m.includes('gate') && m.includes('缺少分支「low」'))).toBe(true)
    expect(messages.some((m) => m.includes('gate') && m.includes('缺少分支「default」'))).toBe(true)
    expect(messages.some((m) => m.includes('gate') && m.includes('缺少分支标签'))).toBe(true)
  })

  it('human_gate 必须同时有 approved 与 rejected 的带标签出边', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: 'gate', type: 'human_gate', config: newNodeConfig('human_gate') },
          { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
        ],
        [
          { from: 'start', to: 'gate' },
          { from: 'gate', to: 'end', branch: 'approved' },
        ],
      ),
    )
    expect(issues.some((i) => i.message.includes('gate') && i.message.includes('rejected'))).toBe(true)
  })

  it('子图内的分支节点同样检查分支出边完整性', () => {
    const cfg = {
      ...newNodeConfig('loop'),
      body: {
        nodes: [
          { key: 'gate', type: 'condition', config: newNodeConfig('condition') },
          { key: 'tail', type: 'end', config: { resultMapping: { v: '1' } } },
        ],
        edges: [{ from: 'gate', to: 'tail' }],
      },
    }
    const issues = validateDslLocal(
      dsl([
        { key: 'start', type: 'start', config: {} },
        { key: 'loop_1', type: 'loop', config: cfg },
        { key: 'end', type: 'end', config: { resultMapping: { v: '1' } } },
      ]),
    )
    expect(issues.some((i) => i.nodeKey === 'loop_1.body#gate' && i.message.includes('缺少分支标签'))).toBe(true)
    expect(issues.some((i) => i.nodeKey === 'loop_1.body#gate' && i.message.includes('缺少分支「yes」'))).toBe(true)
  })

  it('transform 的 target 是定义，不要求先声明变量', () => {
    const issues = validateDslLocal(
      dsl([
        { key: 'start', type: 'start', config: {} },
        {
          key: 'prep',
          type: 'transform',
          config: { mappings: [{ target: 'vars.tmp', template: 'x' }] },
        },
        { key: 'end', type: 'end', config: { resultMapping: { a: 'x' } } },
      ]),
    )
    expect(issues.some((i) => i.nodeKey === 'prep' && i.message.includes('vars.tmp'))).toBe(false)
  })

  it('loop 子图内的迭代变量不按外层作用域报未声明', () => {
    const issues = validateDslLocal(
      dsl([
        { key: 'start', type: 'start', config: {} },
        { key: 'loop_1', type: 'loop', config: newNodeConfig('loop') },
        { key: 'end', type: 'end', config: { resultMapping: { n: '{{ nodes.loop_1.output.count }}' } } },
      ]),
    )
    expect(issues.filter((i) => i.message.includes('vars.item'))).toHaveLength(0)
  })

  it('parallel 少于两个分支时报错', () => {
    const cfg = newNodeConfig('parallel')
    const issues = validateDslLocal(
      dsl([
        { key: 'start', type: 'start', config: {} },
        { key: 'fan', type: 'parallel', config: { ...cfg, branches: { only: { nodes: [], edges: [] } } } },
        { key: 'end', type: 'end', config: { resultMapping: { a: '1' } } },
      ]),
    )
    expect(issues.some((i) => i.message.includes('至少需要两个分支'))).toBe(true)
  })
})

describe('变量写入与引用', () => {
  it('transform 写入的变量在下游可直接引用', () => {
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          {
            key: 'prep',
            type: 'transform',
            config: { mappings: [{ target: 'vars.summary', template: '{{ vars.question }}' }] },
          },
          { key: 'end', type: 'end', config: { resultMapping: { s: '{{ vars.summary }}' } } },
        ],
        [
          { from: 'start', to: 'prep' },
          { from: 'prep', to: 'end' },
        ],
        { question: { type: 'string', required: true } },
      ),
    )
    expect(issues.filter((i) => i.message.includes('vars.summary'))).toHaveLength(0)
  })

  it('loop 的 collect.into 同样视为已定义变量', () => {
    const cfg = { ...newNodeConfig('loop'), collect: { into: 'tags', item: 'value' } }
    const issues = validateDslLocal(
      dsl(
        [
          { key: 'start', type: 'start', config: {} },
          { key: 'loop_1', type: 'loop', config: cfg },
          { key: 'end', type: 'end', config: { resultMapping: { t: '{{ vars.tags }}' } } },
        ],
        [
          { from: 'start', to: 'loop_1' },
          { from: 'loop_1', to: 'end' },
        ],
        { items: { type: 'array', required: true } },
      ),
    )
    expect(issues.filter((i) => i.message.includes('vars.tags'))).toHaveLength(0)
  })

  it('真正没声明的变量仍然报错', () => {
    const issues = validateDslLocal(
      dsl([
        { key: 'start', type: 'start', config: {} },
        { key: 'end', type: 'end', config: { resultMapping: { x: '{{ vars.nope }}' } } },
      ]),
    )
    expect(issues.some((i) => i.message.includes('vars.nope'))).toBe(true)
  })
})

describe('审批人表达式', () => {
  const gate = (approvers: Record<string, unknown>): WorkflowDsl =>
    dsl(
      [
        { key: 'start', type: 'start', config: {} },
        {
          key: 'approve',
          type: 'human_gate',
          config: {
            approvers,
            promptTemplate: '请确认',
            timeoutMs: 86_400_000,
            onTimeout: { action: 'REJECT' },
          },
        },
        { key: 'ok', type: 'end', config: { resultMapping: { ok: 'yes' } } },
        { key: 'no', type: 'end', config: { resultMapping: { ok: 'no' } } },
      ],
      [
        { from: 'start', to: 'approve' },
        { from: 'approve', to: 'ok', branch: 'approved' },
        { from: 'approve', to: 'no', branch: 'rejected' },
      ],
    )

  it('支持子集内的表达式不报错', () => {
    const issues = validateDslLocal(
      gate({
        type: 'EXPRESSION',
        expression: 'user.rank >= 3 and user.id in ["u-1", "u-2"]',
      }),
    )
    expect(issues.filter((i) => (i.message ?? '').includes('表达式'))).toHaveLength(0)
  })

  it('属性名写错当场提示', () => {
    const issues = validateDslLocal(gate({ type: 'EXPRESSION', expression: 'user.level >= 2' }))
    expect(issues.some((i) => i.message.includes('user.level'))).toBe(true)
  })

  it('函数调用不在子集内', () => {
    const issues = validateDslLocal(
      gate({ type: 'EXPRESSION', expression: 'len(user.id) > 3' }),
    )
    expect(issues.some((i) => i.message.includes('表达式'))).toBe(true)
  })

  it('true / null 这类字面量大小写不敏感', () => {
    for (const expression of [
      'user.platformAdmin == true',
      'user.platformAdmin == TRUE',
      'user.role != null',
      'user.role != none',
    ]) {
      const issues = validateDslLocal(gate({ type: 'EXPRESSION', expression }))
      expect(issues.filter((i) => (i.message ?? '').includes('表达式')), expression).toHaveLength(0)
    }
  })

  it('标识符区分大小写', () => {
    const issues = validateDslLocal(gate({ type: 'EXPRESSION', expression: 'User.id == "u-1"' }))
    expect(issues.some((i) => i.message.includes('User'))).toBe(true)
  })

  it('没填表达式要提示', () => {
    const issues = validateDslLocal(gate({ type: 'EXPRESSION' }))
    expect(issues.some((i) => i.message.includes('请填写审批人表达式'))).toBe(true)
  })
})

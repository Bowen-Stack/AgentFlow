import type { FlowEdgeLike, FlowNodeLike } from './flow-convert'
import { readSubgraph } from './subgraph'
import type { SubgraphGraph, SubgraphRef } from './subgraph'
import type { DslNode, WorkflowDsl } from './types'
import type { ValidationIssue } from './validate'

/** 校验问题与执行节点 key 在画布中的定位。纯函数，便于单测。 */

function asRecord(value: unknown): Record<string, unknown> | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  return value as Record<string, unknown>
}

function scoped(dsl: WorkflowDsl, graph: SubgraphGraph): WorkflowDsl {
  return { ...dsl, nodes: graph.nodes, edges: graph.edges }
}

function rootGraph(dsl: WorkflowDsl): SubgraphGraph {
  return { nodes: dsl.nodes, edges: dsl.edges }
}

/**
 * 把 `loop_1.body` / `parallel_1.a` / `loop_1.body.loop_2.body` 这样的子图路径
 * 还原成 SubgraphRef[]。按 DSL 结构逐段匹配（分支名里即使带点也不会解析错）。
 */
export function resolveSubgraphPrefix(dsl: WorkflowDsl, prefix: string): SubgraphRef[] | null {
  if (!prefix) return []
  const walk = (graph: SubgraphGraph, rest: string): SubgraphRef[] | null => {
    for (const node of graph.nodes) {
      const cfg = asRecord(node.config) ?? {}
      const refs: SubgraphRef[] = []
      if (node.type === 'loop') {
        refs.push({ nodeKey: node.key })
      } else if (node.type === 'parallel') {
        const branches = asRecord(cfg.branches) ?? {}
        for (const branch of Object.keys(branches)) {
          refs.push({ nodeKey: node.key, branch })
        }
      }
      for (const ref of refs) {
        const segment = ref.branch ? `${ref.nodeKey}.${ref.branch}` : `${ref.nodeKey}.body`
        if (rest === segment) return [ref]
        if (!rest.startsWith(`${segment}.`)) continue
        const sub = readSubgraph(scoped(dsl, graph), ref)
        if (!sub) continue
        const tail = walk(sub, rest.slice(segment.length + 1))
        if (tail) return [ref, ...tail]
      }
    }
    return null
  }
  return walk(rootGraph(dsl), prefix)
}

export interface IssueTarget {
  path: SubgraphRef[]
  nodeKey?: string
  edge?: { from: string; to: string; branch?: string }
}

/** 校验问题时定位到「哪一层、哪个节点 / 再点选哪条边」。 */
export function resolveIssueTarget(dsl: WorkflowDsl, issue: ValidationIssue): IssueTarget {
  const raw = issue.nodeKey
  const edge = issue.edge ? { ...issue.edge } : undefined
  if (!raw) return { path: [], ...(edge ? { edge } : {}) }
  const hash = raw.lastIndexOf('#')
  if (hash >= 0) {
    const prefix = raw.slice(0, hash)
    const nodeKey = raw.slice(hash + 1)
    const path = resolveSubgraphPrefix(dsl, prefix)
    if (path) return { path, nodeKey, ...(edge ? { edge } : {}) }
  }
  if (dsl.nodes.some((n) => n.key === raw)) {
    return { path: [], nodeKey: raw, ...(edge ? { edge } : {}) }
  }
  // at(undefined) 在子图层里产生的 nodeKey 就是子图前缀本身（如 loop_1.body）
  const path = resolveSubgraphPrefix(dsl, raw)
  if (path) return { path, ...(edge ? { edge } : {}) }
  return { path: [], nodeKey: raw, ...(edge ? { edge } : {}) }
}

export interface ExecutionNodeTarget {
  path: SubgraphRef[]
  nodeKey: string
}

/**
 * 执行记录里的节点 key 形如 `gather#kb#kb_hit`（并行分支）或
 * `polish#1#polish_sign`（循环轮次），把它映射回画布上的子图路径与层内节点 key。
 * 找不到时返回 null（草稿已改动或节点已被删除）。
 */
export function resolveExecutionNodeKey(
  dsl: WorkflowDsl,
  executionKey: string,
): ExecutionNodeTarget | null {
  if (!executionKey) return null
  const segments = executionKey.split('#')
  let graph = rootGraph(dsl)
  let path: SubgraphRef[] = []
  let i = 0
  while (i < segments.length) {
    const key = segments[i]
    const node = graph.nodes.find((n) => n.key === key)
    if (!node) {
      // 循环轮次索引等纯数字段在容器节点处理时已经跳过；这里出现说明是脏 key
      return null
    }
    if (i === segments.length - 1) {
      return { path, nodeKey: key }
    }
    const next = segments[i + 1]
    if (node.type === 'loop') {
      const ref: SubgraphRef = { nodeKey: key }
      const sub = readSubgraph(scoped(dsl, graph), ref)
      if (!sub) return null
      path = [...path, ref]
      graph = sub
      i += 2
      continue
    }
    if (node.type === 'parallel') {
      const branches = asRecord(node.config?.branches) ?? {}
      if (!(next in branches)) return null
      const ref: SubgraphRef = { nodeKey: key, branch: next }
      const sub = readSubgraph(scoped(dsl, graph), ref)
      if (!sub) return null
      path = [...path, ref]
      graph = sub
      i += 2
      continue
    }
    // 普通节点后面还有段：key 不属于任何子图容器，无法定位
    return null
  }
  return null
}

/** 当前层路径对应的校验问题前缀（根层为空串）。 */
export function layerPrefix(path: readonly SubgraphRef[]): string {
  return path
    .map((ref) => (ref.branch ? `${ref.nodeKey}.${ref.branch}` : `${ref.nodeKey}.body`))
    .join('.')
}

/**
 * 某条校验问题是否属于当前层里的某个节点。
 * 既匹配节点自身的问题，也把该节点子图内部的问题聚合到它身上（卡片错误标记）。
 */
export function issueTargetsNode(
  issue: Pick<ValidationIssue, 'nodeKey'>,
  path: readonly SubgraphRef[],
  nodeKey: string,
): boolean {
  const raw = issue.nodeKey
  if (!raw) return false
  const prefix = layerPrefix(path)
  const exact = prefix ? `${prefix}#${nodeKey}` : nodeKey
  if (raw === exact) return true
  // 该节点子图的内部节点：根层是 `loop_1.body#x`，子图层里是 `prefix.loop_1.body#x` / `prefix#loop_1.body...`
  const childBase = prefix ? `${prefix}.${nodeKey}` : nodeKey
  return (
    raw.startsWith(`${exact}.`) ||
    raw.startsWith(`${exact}#`) ||
    raw.startsWith(`${childBase}.`) ||
    raw.startsWith(`${childBase}#`)
  )
}

export function issuesForNode(
  issues: readonly ValidationIssue[],
  path: readonly SubgraphRef[],
  nodeKey: string,
): ValidationIssue[] {
  return issues.filter((issue) => issueTargetsNode(issue, path, nodeKey))
}

/** 节点在画布上的祖先节点类型（用于判断试跑是否会被上游结构拒绝）。 */
export function ancestorNodeTypes(
  nodes: readonly (FlowNodeLike | DslNode)[],
  edges: readonly (FlowEdgeLike | { from: string; to: string })[],
  targetKey: string,
): string[] {
  const typeOf = new Map<string, string>()
  for (const node of nodes) {
    const item = node as { id?: string; key?: string; data?: { nodeType?: string }; type?: string }
    const key = item.id ?? item.key
    const type = item.data?.nodeType ?? (typeof item.type === 'string' ? item.type : undefined)
    if (key && type) typeOf.set(key, type)
  }
  const incoming = new Map<string, string[]>()
  for (const edge of edges) {
    const e = edge as { source?: string; target?: string; from?: string; to?: string }
    const from = e.source ?? e.from
    const to = e.target ?? e.to
    if (!from || !to) continue
    const list = incoming.get(to)
    if (list) list.push(from)
    else incoming.set(to, [from])
  }
  const seen = new Set<string>()
  const stack = [...(incoming.get(targetKey) ?? [])]
  const types: string[] = []
  while (stack.length) {
    const cur = stack.pop() as string
    if (seen.has(cur)) continue
    seen.add(cur)
    const type = typeOf.get(cur)
    if (type) types.push(type)
    stack.push(...(incoming.get(cur) ?? []))
  }
  return types
}
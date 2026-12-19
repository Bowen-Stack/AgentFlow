import type { FlowEdgeLike, FlowNodeLike } from './flow-convert'
import { branchOptions } from './types'

/** 落线前的即时校验。返回 null 表示可连；返回文案时画布直接提示，不再等发布期 422。
 * 规则与发布期校验保持一致，只做前置提示，不新增约束。 */
export interface ConnectionLike {
  source: string
  target: string
  sourceHandle?: string | null
  targetHandle?: string | null
  /** 分支节点出边必须给出的 branch 标签。 */
  branch?: string | null
}

export interface ConnectionOptions {
  /** 画布会在落线后弹分支选择时先放行无标签连接（选完分支才真正建边）。 */
  allowUnlabeledBranch?: boolean
}

export function connectionProblem(
  nodes: FlowNodeLike[],
  edges: FlowEdgeLike[],
  conn: ConnectionLike,
  inSubgraph = false,
  options: ConnectionOptions = {},
): string | null {
  const source = nodes.find((n) => n.id === conn.source)
  const target = nodes.find((n) => n.id === conn.target)
  if (!source || !target) return '连线的两端必须都在当前画布里'
  if (conn.source === conn.target) return '节点不能连到自己'
  if (source.data.nodeType === 'end') return 'end 是收口节点，不能再往外连出边'
  if (target.data.nodeType === 'start') {
    return inSubgraph
      ? '子图没有 start，入口由上层节点决定'
      : 'start 是入口，不能作为连线终点'
  }
  if (nodeRequiresBranch(source)) {
    const branch = typeof conn.branch === 'string' ? conn.branch.trim() : ''
    if (!branch) {
      if (!options.allowUnlabeledBranch) {
        return `${source.data.nodeType} 节点的连线必须选择分支`
      }
      return null
    }
    const allowed = branchOptions({
      type: source.data.nodeType,
      config: (source.data.config ?? {}) as Record<string, unknown>,
    })
    if (allowed.length && !allowed.includes(branch)) {
      return source.data.nodeType === 'human_gate'
        ? `human_gate 的分支只能是 approved / rejected，当前是「${branch}」`
        : `分支「${branch}」不在 condition 的 cases / elseBranch 里`
    }
    if (
      edges.some(
        (e) =>
          String(e.source) === conn.source &&
          typeof e.label === 'string' &&
          e.label === branch,
      )
    ) {
      return `分支「${branch}」已经有出边`
    }
    return null
  }
  // 非分支节点按 source→target 去重；分支节点按分支标签区分（两条不同分支可指向同一节点）。
  if (edges.some((e) => String(e.source) === conn.source && String(e.target) === conn.target)) {
    return '这条连线已经存在'
  }
  return null
}

/** 分支节点（condition / human_gate）的出边必须带分支标签。 */
export function nodeRequiresBranch(node: FlowNodeLike): boolean {
  return node.data.nodeType === 'condition' || node.data.nodeType === 'human_gate'
}

/** 已有的分支节点出边是否缺少分支标签（画布用红色标记这类历史/手写连线）。 */
export function edgeMissingBranch(nodes: FlowNodeLike[], edge: FlowEdgeLike): boolean {
  const source = nodes.find((n) => n.id === String(edge.source))
  if (!source || !nodeRequiresBranch(source)) return false
  return typeof edge.label !== 'string' || edge.label.trim().length === 0
}

/** 单节点试跑的前置约束：前后端同一口径（后端 PREVIEW-STRUCTURE-001）。
 * 不支持的节点 / 上游结构不隐藏入口，而是禁用按钮并说明原因。 */

export const PREVIEW_UNSUPPORTED_TYPES = ['start', 'end', 'loop', 'parallel', 'human_gate'] as const

const TYPE_LABELS: Record<string, string> = {
  loop: '循环',
  parallel: '并行',
  human_gate: '人工审批',
  start: '起点',
  end: '收口',
}

export interface PreviewContext {
  nodeType: string
  /** 当前节点是否位于 loop.body / parallel.branches 子图内。 */
  inSubgraph?: boolean
  /** 上游节点的类型（用于检测裁剪会把 loop / parallel / human_gate 带进来）。 */
  ancestorTypes?: Iterable<string>
}

/** 返回 null 表示可以试跑；返回字符串表示禁用原因（直接展示给用户）。 */
export function previewBlockReason(ctx: PreviewContext): string | null {
  if (ctx.nodeType === 'start') return '起点节点没有上游可裁剪，无需试跑；请直接「运行」完整流程'
  if (ctx.nodeType === 'end') return '收口节点请通过「运行」完整流程查看结果'
  if (ctx.nodeType === 'loop') {
    return '循环节点不支持试跑：试跑无法维护循环迭代语义，请用「运行」跑完整流程'
  }
  if (ctx.nodeType === 'parallel') {
    return '并行节点不支持试跑：试跑无法维护分支汇合语义，请用「运行」跑完整流程'
  }
  if (ctx.nodeType === 'human_gate') {
    return '人工审批节点不支持试跑：审批需要真实挂起与裁决，请用「运行」跑完整流程'
  }
  if (ctx.inSubgraph) return '子图内的节点不支持试跑：请回到根层，或用「运行」跑完整流程'
  for (const type of ctx.ancestorTypes ?? []) {
    if (type === 'loop' || type === 'parallel' || type === 'human_gate') {
      return `上游包含${TYPE_LABELS[type] ?? type}节点，无法单独试跑；请用「运行」跑完整流程`
    }
  }
  return null
}

export function isPreviewUnsupported(type: string): boolean {
  return (PREVIEW_UNSUPPORTED_TYPES as readonly string[]).includes(type)
}
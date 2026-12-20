import type { NodeType } from './types'
import { displayModelName, isLegacyOfflineModel } from './model-presets'
import {
  PARALLEL_JOIN_POLICIES,
  SUBWORKFLOW_VERSION_POLICIES,
} from './contract-enums'

/** 取值统一来自 contract-enums.ts；这里保留再导出兼容既有 import 路径，
 * contract-enums.spec.ts 会拿 models.py 做快照比对，防止枚举漂移。 */
export { PARALLEL_JOIN_POLICIES, SUBWORKFLOW_VERSION_POLICIES } from './contract-enums'

/** 节点卡片的呈现规则集中在这里：编排画布与执行态画布共用同一套口径。
 * 颜色一律返回设计令牌，不出现原始色值（design-redlines 守卫）。 */

export type NodeCategory = 'exec' | 'control' | 'boundary'

const CONTROL_TYPES = new Set(['condition', 'loop', 'parallel'])
const BOUNDARY_TYPES = new Set(['start', 'end', 'transform'])

export function nodeCategory(type: string): NodeCategory {
  if (CONTROL_TYPES.has(type)) return 'control'
  if (BOUNDARY_TYPES.has(type)) return 'boundary'
  return 'exec'
}

export function categoryColor(category: NodeCategory): string {
  if (category === 'control') return 'var(--af-node-control)'
  if (category === 'boundary') return 'var(--af-neutral)'
  return 'var(--af-accent)'
}

/** 状态色严格守三色语义：完成=中性、进行/挂起=强调、失败=危险、跳过=faint。 */
export function statusColor(status?: string | null): string | null {
  switch (status) {
    case 'SUCCEEDED':
      return 'var(--af-neutral)'
    case 'FAILED':
    case 'TIMED_OUT':
    case 'CANCELLED':
      return 'var(--af-danger)'
    case 'RUNNING':
    case 'SUSPENDED':
    case 'PENDING':
      return 'var(--af-accent)'
    case 'SKIPPED':
      return 'var(--af-text-faint)'
    default:
      return null
  }
}

export interface InlineField {
  key: string
  label: string
  value: string
  kind: 'text' | 'number' | 'select' | 'picker'
  options?: readonly string[]
  /** 嵌套结构只展示摘要，避免内联编辑破坏 cases / mappings 等数组结构。 */
  readOnly?: boolean
}

function text(value: unknown): string {
  return value === undefined || value === null ? '' : String(value)
}

function count(value: unknown): number {
  if (Array.isArray(value)) return value.length
  if (value && typeof value === 'object') return Object.keys(value as object).length
  return 0
}

/** 每类节点挑 1~2 个最常改的顶层字段做内联编辑；复杂结构仍交给完整配置抽屉。 */
export function inlineFields(type: string, config: Record<string, unknown>): InlineField[] {
  switch (type) {
    case 'llm':
      return [
        // 模型不让人对着文本框盲填 id：点开是预设清单 + 一次填 Key 就能连上的向导。
        { key: 'model', label: '模型', value: displayModelName(config), kind: 'picker' },
        { key: 'promptTemplate', label: '提示词', value: text(config.promptTemplate), kind: 'text' },
      ]
    case 'agent':
      return [
        { key: 'model', label: '模型', value: displayModelName(config), kind: 'picker' },
        {
          key: 'userPromptTemplate',
          label: '用户输入',
          value: text(config.userPromptTemplate),
          kind: 'text',
        },
      ]
    case 'tool':
      return [
        { key: 'connectorId', label: '连接器', value: text(config.connectorId), kind: 'text' },
        { key: 'operation', label: '操作', value: text(config.operation), kind: 'text' },
      ]
    case 'mcp':
      return [
        { key: 'connectorId', label: '连接器', value: text(config.connectorId), kind: 'text' },
        {
          key: 'capability',
          label: '能力',
          value: config.capability === 'prompt' ? '提示模板' : '资源读取',
          kind: 'text',
        },
        {
          key: 'locator',
          label: config.capability === 'prompt' ? '提示名' : 'URI',
          value: text(config.capability === 'prompt' ? config.promptName : config.uri),
          kind: 'text',
        },
      ]
    case 'retrieval':
      return [
        {
          key: 'knowledgeBaseIds',
          label: '文档集',
          value: `已选 ${count(config.knowledgeBaseIds)} 个知识库`,
          kind: 'text',
          readOnly: true,
        },
        { key: 'topK', label: 'TopK', value: text(config.topK), kind: 'number' },
      ]
    case 'condition':
      return [
        { key: 'elseBranch', label: '默认分支', value: text(config.elseBranch), kind: 'text' },
        {
          key: 'cases',
          label: '分支条件',
          value: (Array.isArray(config.cases) ? config.cases : [])
            .map((c) => `${text((c as Record<string, unknown>).name)}: ${text((c as Record<string, unknown>).when)}`)
            .join(' / '),
          kind: 'text',
          readOnly: true,
        },
      ]
    case 'transform':
      return [{
        key: 'mappings',
        label: '写回变量',
        value: (Array.isArray(config.mappings) ? config.mappings : [])
          .map((m) => text((m as Record<string, unknown>).target))
          .filter(Boolean)
          .join(' / '),
        kind: 'text',
        readOnly: true,
      }]
    case 'human_gate':
      return [
        { key: 'promptTemplate', label: '审批提示', value: text(config.promptTemplate), kind: 'text' },
        { key: 'timeoutMs', label: '超时(ms)', value: text(config.timeoutMs), kind: 'number' },
      ]
    case 'subworkflow':
      return [
        { key: 'definitionId', label: '子流程 ID', value: text(config.definitionId), kind: 'text' },
        {
          key: 'versionPolicy',
          label: '版本策略',
          value: text(config.versionPolicy),
          kind: 'select',
          options: SUBWORKFLOW_VERSION_POLICIES,
        },
      ]
    case 'loop':
      return [
        { key: 'itemsExpression', label: '遍历表达式', value: text(config.itemsExpression), kind: 'text' },
        { key: 'maxIterations', label: '最大轮次', value: text(config.maxIterations), kind: 'number' },
      ]
    case 'parallel':
      return [
        { key: 'join', label: '汇聚', value: text(config.join), kind: 'select', options: PARALLEL_JOIN_POLICIES },
        { key: 'maxConcurrency', label: '并发上限', value: text(config.maxConcurrency), kind: 'number' },
      ]
    case 'end':
      return [{
        key: 'resultMapping',
        label: '结果映射',
        value: Object.keys((config.resultMapping as Record<string, unknown>) ?? {}).join(' / '),
        kind: 'text',
        readOnly: true,
      }]
    default:
      return []
  }
}

/** 标题栏下的一行结构摘要，让 loop / parallel / human_gate 的内部信息在图上看得见。 */
export function nodeSummary(type: string, config: Record<string, unknown>): string {
  switch (type) {
    case 'llm':
      // 旧草稿里若还是已移除的离线模型，卡片直接给出下一步。
      return isLegacyOfflineModel(config) || !text(config.model)
        ? '点击「模型」接入真实服务'
        : ''
    case 'retrieval':
      return `${count(config.knowledgeBaseIds)} 个知识库 · 真实文档检索 · TopK ${text(config.topK) || '5'}`
    case 'condition':
      return `${count(config.cases)} 个条件分支`
    case 'loop': {
      const body = config.body as { nodes?: unknown[] } | undefined
      return `子图 ${count(body?.nodes)} 节点 · 变量 ${text(config.itemVar) || 'item'}`
    }
    case 'parallel': {
      const branches = config.branches as Record<string, { nodes?: unknown[] }> | undefined
      const names = branches ? Object.keys(branches) : []
      return `${names.length} 条分支：${names.join(' / ')}`
    }
    case 'human_gate': {
      const approvers = config.approvers as Record<string, unknown> | undefined
      const users = Array.isArray(approvers?.userIds)
        ? (approvers?.userIds as string[]).join(', ')
        : undefined
      const rule = approvers?.type === 'EXPRESSION'
        ? `表达式 ${text(approvers.expression)}`
        : `${text(approvers?.type)} ${text(approvers?.role ?? users)}`
      return `审批人 ${rule.trim()}`
    }
    case 'start':
      return '入口：校验并合并初始变量'
    case 'end':
      return '结果映射输出'
    case 'transform':
      return `${count(config.mappings)} 条写回规则`
    case 'subworkflow':
      return `版本 ${text(config.versionPolicy) || 'LATEST_PUBLISHED'}`
    default:
      return ''
  }
}

export const NODE_TYPE_LABELS: Record<NodeType, string> = {
  start: '起点',
  llm: '模型调用',
  tool: '工具调用',
  mcp: 'MCP 资源/提示',
  agent: '智能体循环',
  condition: '条件分支',
  transform: '变量写回',
  subworkflow: '子流程',
  loop: '循环',
  parallel: '并行',
  human_gate: '人工审批',
  end: '收口',
  retrieval: '检索',
}

/** 配置面板里的简短使用说明（每个节点类型一条）。 */
export const NODE_HELP: Record<NodeType, string> = {
  start: '工作流入口：校验并合并初始变量，入参在底部「变量」面板声明，运行时填写。',
  llm: '单次模型调用：提示词里用 {{ vars.x }} 引用变量、{{ nodes.up.output.text }} 引用上游输出；模型来源可选进程默认或已建连接。',
  tool: '调用 HTTP 或 MCP 连接器暴露的工具：先选连接器，再填操作名（HTTP）或工具名（MCP），参数用映射逐项对应。',
  mcp: '读取 MCP 服务的资源（uri）或提示模板（promptName）；资源与提示名可从连接器清单下拉选择。',
  agent: '模型自主选择工具的多步循环：配置模型来源、用户输入模板与工具列表，步数受「最大步数」约束。',
  retrieval: '从勾选的知识库检索真实文档片段：命中原文写入 output.text，下游可用 nodes.<key>.output.text 引用。',
  condition: '按 when 表达式选择分支：每个 case 与 elseBranch 都必须有一条带对应分支标签的出边。',
  transform: '把模板渲染结果写回 vars.*：target 是变量定义，不必先在变量面板声明。',
  subworkflow: '调用另一个已发布工作流：选择目标工作流与版本策略，输入输出通过映射传递。',
  loop: '遍历数组并重复执行 body 子图：itemsExpression 给出数组，子图内可直接用 itemVar / indexVar。',
  parallel: '多条分支并发执行后汇合：每个分支是一张独立子图，至少需要两个分支。',
  human_gate: '人工审批闸门：挂起执行等待指定审批人通过或驳回，两条出边固定为 approved / rejected。',
  end: '收口节点：用结果映射把变量或节点输出组装成工作流最终结果。',
}

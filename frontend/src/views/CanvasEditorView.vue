<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { VueFlow } from '@vue-flow/core'
import type { Connection, Edge as FlowEdge, Node as FlowNode } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import { workflowApi, executionApi, llmApi, connectorApi, knowledgeApi } from '@/api'
import { ApiError } from '@/api/http'
import { describeError, errorText } from '@/api/errors'
import { bindConnectionToLlmNodes, inspectLegacyDsl } from '@/dsl/legacy-dsl'
import {
  flowToDsl,
  dslToFlow,
  newNodeConfig,
  edgeId,
  AF_NODE_TYPE,
} from '@/dsl/flow-convert'
import { NODE_TYPES } from '@/dsl/contract-enums'
import { addEdge, removeEdge as removeEdgeOp, removeNode as removeNodeOp, markSelectedEdge, setEdgeBranch } from '@/dsl/graph-ops'
import type { CanvasEdge } from '@/dsl/graph-ops'
import type { FlowNodeLike } from '@/dsl/flow-convert'
import { MAX_SUBGRAPH_DEPTH, validateDslLocal } from '@/dsl/validate'
import type { ValidationIssue } from '@/dsl/validate'
import { initialVariables } from '@/dsl/run-defaults'
import { missingRequired } from '@/dsl/run-input'
import { connectionProblem, edgeMissingBranch, nodeRequiresBranch } from '@/dsl/connection'
import { autoLayout } from '@/dsl/auto-layout'
import { SnapshotHistory } from '@/dsl/history'
import {
  ancestorNodeTypes,
  issueTargetsNode,
  resolveExecutionNodeKey,
  resolveIssueTarget,
} from '@/dsl/locate'
import { previewBlockReason } from '@/dsl/preview'
import NodeSearch from '@/components/canvas/NodeSearch.vue'
import FlowMinimap from '@/components/canvas/FlowMinimap.vue'
import { WORKFLOW_TEMPLATES } from '@/dsl/templates'
import type { WorkflowTemplate } from '@/dsl/templates'
import {
  readSubgraphPath,
  subgraphRemovalError,
  writeSubgraphPath,
} from '@/dsl/subgraph'
import type { SubgraphRef } from '@/dsl/subgraph'
import type { DslDefaults, DslNode, NodeType, VariableSpec, WorkflowDsl } from '@/dsl/types'
import type { LlmDefaults } from '@/dsl/types'
import { branchOptions } from '@/dsl/types'
import type {
  WorkflowDefinitionDto,
  LlmConnectionConfig,
  KnowledgeBaseDto,
  ProbeModelItem,
  ConnectorDto,
} from '@/types/api'
import type { ModelFactsDto } from '@/types/api'
import NodePalette from '@/components/canvas/NodePalette.vue'
import ConfigDrawer from '@/components/canvas/ConfigDrawer.vue'
import VariablesPanel from '@/components/canvas/VariablesPanel.vue'
import DslSourcePanel from '@/components/canvas/DslSourcePanel.vue'
import WorkflowNode from '@/components/canvas/WorkflowNode.vue'
import ModelHub from '@/components/canvas/ModelHub.vue'
import NodePreviewPanel from '@/components/canvas/NodePreviewPanel.vue'
import RunVariablesForm from '@/components/canvas/RunVariablesForm.vue'
import WorkflowDefaultsDialog from '@/components/canvas/WorkflowDefaultsDialog.vue'
import { displayModelName } from '@/dsl/model-presets'
import { probeErrorMessage, withProbeItems } from '@/dsl/model-connection'
import type { ConnectModelResult } from '@/dsl/model-connection'
import { canAdminRole, canEditRole, currentSpaceRole, isViewerRole } from '@/utils/roles'

/** 节点数超过该阈值时开启视口可见区域渲染（Vue Flow onlyRenderVisibleElements）。 */
const LARGE_GRAPH_THRESHOLD = 32
/** 节点数达到该阈值时显示缩略图。 */
const MINIMAP_THRESHOLD = 5
const NODE_DRAG_MIME = 'application/x-agentflow-node'

interface FlowStoreLike {
  screenToFlowCoordinate?: (point: { x: number; y: number }) => { x: number; y: number }
  setCenter?: (x: number, y: number, opts?: { zoom?: number; duration?: number }) => void
  fitView?: (opts?: { padding?: number; nodes?: string[]; duration?: number }) => Promise<boolean> | boolean
}

interface EdgeUpdateLike {
  edge?: { id?: string }
  connection?: Connection
}

const route = useRoute()
const router = useRouter()
const workflowId = route.params.id as string

/** 当前空间角色：VIEWER 只读；发布/回滚还要求 OWNER/ADMIN。 */
const role = computed(() => currentSpaceRole())
const isViewer = computed(() => isViewerRole(role.value))
const canEdit = computed(() => canEditRole(role.value))
const canPublish = computed(() => canAdminRole(role.value))

const def = ref<WorkflowDefinitionDto | null>(null)
const nodes = ref<FlowNodeLike[]>([])
const edges = ref<CanvasEdge[]>([])
const variables = ref<Record<string, VariableSpec>>({})
const defaults = ref<DslDefaults>({})
/** 多选节点（Ctrl 点击 / Shift 框选）；单选时 selectedKey 返回唯一 id。 */
const selectedKeys = ref<string[]>([])
const selectedKey = computed<string | null>(() =>
  selectedKeys.value.length === 1 ? selectedKeys.value[0] : null,
)
const selectedEdgeId = ref<string | null>(null)
/** 从分支节点拉出的连线：先选分支，选完才真正落到画布上（不再产生无标签出边）。 */
const pendingConnection = ref<{ source: string; target: string; replaceEdgeId?: string } | null>(null)

/** 画布窄屏：只读预览，避免面向桌面的编辑器在小屏上错位。 */
const narrow = ref(false)
/** 首次进入画布的引导弹层。 */
const ONBOARD_KEY = 'af.canvas.onboarded.v1'
const onboardOpen = ref(false)
const onboardStep = ref(0)
/** 校验问题列表是否展开。 */
const issuesOpen = ref(false)
/** 服务端返回的字段级校验错误（与本地预校验一起完整展示）。 */
const errorFields = ref<{ field: string; message: string }[]>([])

let saveTimer: ReturnType<typeof setTimeout> | null = null
let suppressWatch = true
/** 最近一次落盘的 DSL 快照；选中态变化不进 DSL，不应触发保存。 */
let lastSavedJson = ''
/** 最近一次已知的服务端草稿校验值：保存时作为 If-Match 发送，成功后更新。 */
let draftChecksum: string | null = null
/** 串行化保存：自动保存与冻结/发布/运行并发时，每次都保存调用时刻的最新草稿。 */
let saveQueue: Promise<boolean> = Promise.resolve(true)
const sourceMode = ref(false)
const issues = ref<ValidationIssue[]>([])
/** 有未保存修改（防抖等待中、保存进行中或保存失败都保持 true）。 */
const dirty = ref(false)
const saveState = ref<'saved' | 'dirty' | 'saving' | 'error'>('saved')
/** 服务端已有更新版本（If-Match 失败）：暂停自动保存，等待用户选择重新加载或另存。 */
const draftConflict = ref<{ currentChecksum: string | null } | null>(null)
const saveLabel = computed(() => {
  if (draftConflict.value) return '草稿冲突'
  if (saveState.value === 'saving') return '保存中…'
  if (saveState.value === 'error') return '保存失败'
  if (dirty.value || saveState.value === 'dirty') return '有未保存修改'
  return '已保存'
})
const notice = ref<string | null>(null)
const error = ref<string | null>(null)
const runDialog = ref(false)
/** 运行弹窗里的入参：按变量声明类型填写，避免手写 JSON 出错。 */
const runVariables = ref<Record<string, unknown>>({})
/** 正在试跑的节点 key；为空表示面板关闭。 */
const previewKey = ref<string | null>(null)
const defaultsOpen = ref(false)
const busy = ref(false)
/** 双击画布 / 空格唤起的节点搜索，以及多节点复制粘贴。 */
const searchOpen = ref(false)
const clipboardNodes = ref<FlowNodeLike[]>([])
const clipboardEdges = ref<CanvasEdge[]>([])
let pasteCount = 0
const templateOpen = ref(false)
const pendingTemplate = ref<WorkflowTemplate | null>(null)
/** 从节点卡片 / 配置抽屉唤起的模型接入向导；值为目标节点 id。 */
const modelHubFor = ref<string | null>(null)
/** 本空间的知识库，供 retrieval 节点选择文档集。 */
const knowledgeBases = ref<{ id: string; name: string; documentCount: number }[]>([])
/** 当前空间全部启用的连接器（模型 / HTTP / MCP），供 tool / mcp / agent 配置下拉。 */
const connectors = ref<ConnectorDto[]>([])
/** 可被 subworkflow 调用的工作流列表。 */
const workflowOptions = ref<{ id: string; name: string }[]>([])

/** 撤销 / 重做栈：快照包含整份 DSL（含子图）与当前子图路径。 */
const history = new SnapshotHistory()
const canUndo = ref(false)
const canRedo = ref(false)
let pendingHistoryKind: string | null = null
let dragActive = false

/** Vue Flow 暴露的实例（@init）与视口状态，供拖放落点、缩略图与定位使用。 */
const flowStore = shallowRef<FlowStoreLike | null>(null)
const viewport = ref({ x: 0, y: 0, zoom: 1 })
const paneRef = ref<HTMLElement | null>(null)
const paneSize = ref({ width: 0, height: 0 })

const largeGraph = computed(() => nodes.value.length >= LARGE_GRAPH_THRESHOLD)
const showMinimap = computed(() => nodes.value.length >= MINIMAP_THRESHOLD)

/** 当前账号只读，或窄屏简化显示时，画布不可编辑。 */
const canvasEditable = computed(() => canEdit.value && !narrow.value)
const editDisabledTitle = computed(() =>
  narrow.value
    ? '窄屏下画布为只读预览，请在较宽的屏幕上编辑'
    : '只读成员不能编辑工作流：需要编辑（EDITOR）或更高权限',
)
const publishDisabledTitle = computed(() =>
  narrow.value
    ? '窄屏下画布为只读预览，请在较宽的屏幕上发布'
    : !canEdit.value
      ? '只读成员不能发布：需要空间管理员（ADMIN / OWNER）权限'
      : '发布需要空间管理员（ADMIN / OWNER）权限',
)
const runDisabledTitle = computed(() =>
  narrow.value
    ? '窄屏下画布为只读预览，请在较宽的屏幕上运行'
    : '只读成员不能运行工作流：需要编辑（EDITOR）或更高权限',
)

function markHistoryKind(kind: string): void {
  pendingHistoryKind = kind
}

function syncHistoryFlags(): void {
  canUndo.value = history.canUndo
  canRedo.value = history.canRedo
}

function snapshotState(): string {
  return JSON.stringify({ dsl: toDsl(), path: path.value })
}

function resetHistory(): void {
  history.reset(snapshotState())
  syncHistoryFlags()
}

async function loadKnowledgeBases(): Promise<void> {
  try {
    const rows: KnowledgeBaseDto[] = await knowledgeApi.bases()
    knowledgeBases.value = rows.map((b) => ({
      id: b.id,
      name: b.name,
      documentCount: b.documentCount,
    }))
  } catch {
    // 知识库列表只影响 retrieval 的可选项，拿不到不该阻断画布
    knowledgeBases.value = []
  }
}

/** 抽屉里的「立即拉取模型」：复用连接器页同一套探测 + 写回 config 的流程。 */
async function probeConnectionModels(id: string): Promise<void> {
  if (!canEdit.value) return
  try {
    const probe = await connectorApi.probeModels(id)
    if (!probe.ok || !probe.models.length) {
      notice.value = `没能连上：${probeErrorMessage(probe.errorCode)}`
      return
    }
    const rows = await connectorApi.list()
    const row = rows.find((c) => c.id === id)
    const cfg = (row?.config ?? {}) as LlmConnectionConfig
    const keep = cfg.defaultModel && probe.models.includes(cfg.defaultModel)
    await connectorApi.update(id, {
      config: {
        ...withProbeItems(cfg, probe.items),
        models: probe.models,
        defaultModel: keep ? cfg.defaultModel : probe.models[0],
      },
    })
    await loadLlmConnections()
    const facts = probe.items.filter((i) => i.contextWindow || i.maxOutputTokens).length
    notice.value = facts
      ? `连接可用，已拉取 ${probe.models.length} 个模型（其中 ${facts} 个带上游能力字段）`
      : `连接可用，已拉取 ${probe.models.length} 个模型；现在可在 model 下拉里选`
  } catch (e) {
    notice.value = `没能连上：${errorText(e)}`
  }
}

function goKnowledge(): void {
  void router.push('/knowledge')
}

/** 内置示例的 llm 节点全是 mock：一键整层挂到第一条可用连接，不必逐节点改。 */
function applyConnectionToAllLlm(): void {
  if (!canEdit.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能修改工作流'
    return
  }
  const target = llmConnections.value[0]
  if (!target) {
    quickConnectDemoModel()
    return
  }
  if (!target.defaultModel) {
    notice.value = `「${target.name}」还没有默认模型：点「立即拉取模型」，或到「连接器」页设置后再切`
    return
  }
  let count = 0
  for (const n of nodes.value) {
    if (n.data.nodeType !== 'llm') continue
    patchNodeConfig(n.id, {
      connectionId: target.id,
      provider: 'openai-compatible',
      model: target.defaultModel,
    })
    count += 1
  }
  notice.value = `已把 ${count} 个 llm 节点切到「${target.name}」，点「运行」即按当前草稿走该连接`
}

/** 演示态提示条上的一步到位入口：直接把第一个 llm 节点带进模型接入向导。 */
function quickConnectDemoModel(): void {
  const target = nodes.value.find((n) => n.data.nodeType === 'llm')
  if (!target) {
    notice.value = '画布上还没有 llm 节点，先从左侧添加一个'
    return
  }
  selectNode(target.id)
  openModelHub(target.id)
}
/** 运行弹窗里标出必填项，其余是流程内部变量，保持默认即可。 */
const requiredVariableNames = computed(() =>
  Object.entries(variables.value)
    .filter(([, spec]) => spec.required)
    .map(([name]) => name)
    .join('、') || '无',
)

const runMissing = computed(() => missingRequired(variables.value, runVariables.value))

/** 根层 DSL：唯一真源。画布上正在编辑的可能是它内部的某一层子图。 */
const rootDsl = ref<WorkflowDsl | null>(null)
/** 当前画布所在位置；空数组表示根层，每项是相对上一层的子图引用。 */
const path = ref<SubgraphRef[]>([])
const inSubgraph = computed(() => path.value.length > 0)

/** 当前画布这一层对应的 DSL（不含子图写回）。 */
function layerDsl(): WorkflowDsl {
  return flowToDsl({ nodes: nodes.value, edges: edges.value }, variables.value, defaults.value)
}

/** 演示态：整图没有真实模型 / 文档检索时，把「输出是示例文本」摆在明面上。 */
const legacyState = computed(() => inspectLegacyDsl(layerDsl()))

/**
 * 把「画布当前层」合并回整份 DSL。
 * 子图编辑时只替换当前层的 nodes/edges，外层内容与根层变量原样保留，
 * 这样自动保存 / 版本对比拿到的始终是完整 DSL，而不是一张局部图。
 */
function toDsl(): WorkflowDsl {
  const layer = layerDsl()
  const base = rootDsl.value
  if (!base || !path.value.length) return layer
  const written = writeSubgraphPath(base, path.value, {
    nodes: layer.nodes,
    edges: layer.edges,
  })
  // 变量与 defaults 只在根层维护（变量面板始终编辑根层），子图内也要同步过去
  return { ...written, variables: variables.value, defaults: defaults.value }
}

// Vue Flow 深层泛型与 vue-tsc 的相性差：状态侧用结构化 like-types，模板边界一次性断言
const nodesForFlow = computed({
  get: () => nodes.value as unknown as FlowNode[],
  set: (v) => {
    nodes.value = v as unknown as FlowNodeLike[]
  },
})
const edgesForFlow = computed({
  get: () =>
    edges.value.map((e) => ({
      ...e,
      class: edgeMissingBranch(nodes.value, e) ? 'af-edge--invalid' : undefined,
    })) as unknown as FlowEdge[],
  set: (v) => {
    edges.value = v as unknown as CanvasEdge[]
  },
})

// VueFlow 通过 expose 把实例方法挂到模板 ref 上（fitView / setViewport 等）。
// 只声明这里用到的那一个，避免把整份实例类型引进来和 vue-tsc 打架。
const flowRef = ref<{ fitView?: (opts?: { padding?: number }) => Promise<boolean> } | null>(null)

/**
 * 装载一层图之后把整张图放进视口。
 *
 * 位置是 DSL 里存的绝对坐标，12 个节点的流程很容易比视口宽——不 fit 的话首屏只看到
 * 前几个节点，末尾的 end 被裁在视口外（看起来像“图坏了”）。等一帧再 fit：节点尺寸
 * 要等组件渲染完才量得到，早一拍 fit 会按 0 尺寸算，结果仍是歪的。
 */
let fitPending = false
let fitPendingTimer: ReturnType<typeof setTimeout> | null = null

function fitViewSoon(): void {
  fitPending = true
  if (fitPendingTimer !== null) clearTimeout(fitPendingTimer)
  // 只在一小段时间内接受 nodes-initialized 触发的补一次 fit：初次装载时节点尺寸要等
  // 渲染后才量得到；但之后拖拽/新增节点也会再发 nodes-initialized，若无条件 fit 会把
  // 用户刚拖到指定位置的节点重新居中移走。
  fitPendingTimer = setTimeout(() => {
    fitPending = false
    fitPendingTimer = null
  }, 400)
  void nextTick(() => {
    requestAnimationFrame(() => {
      void flowRef.value?.fitView?.({ padding: 0.15 })
    })
  })
}

/** 节点尺寸就绪事件：只在最近一次 fitViewSoon 请求的窗口内补一次 fit。 */
function onNodesInitialized(): void {
  if (!fitPending) return
  fitPending = false
  if (fitPendingTimer !== null) {
    clearTimeout(fitPendingTimer)
    fitPendingTimer = null
  }
  void flowRef.value?.fitView?.({ padding: 0.15 })
}

const dslForSource = computed<WorkflowDsl>(() => toDsl())

const selectedNode = computed<DslNode | null>(() => {
  const n = nodes.value.find((x) => x.id === selectedKey.value)
  if (!n) return null
  const config = (n.data.config ?? {}) as Record<string, unknown>
  return {
    key: n.id,
    type: n.data.nodeType,
    name: n.data.label === n.id ? undefined : n.data.label,
    timeoutMs: n.data.timeoutMs,
    config,
  }
})

/** 当前选中节点的试跑禁用原因；可试跑时为 null。 */
const selectedPreviewBlockReason = computed(() =>
  selectedKey.value ? previewBlockReasonFor(selectedKey.value) : null,
)

/** 当前选中节点的上游节点（供配置抽屉的引用选择器列出 nodes.* 输出）。 */
const upstreamNodes = computed(() => {
  const target = selectedKey.value
  if (!target) return []
  const incoming = new Map<string, string[]>()
  for (const e of edges.value) {
    const list = incoming.get(e.target)
    if (list) list.push(e.source)
    else incoming.set(e.target, [e.source])
  }
  const seen = new Set<string>()
  const stack = [...(incoming.get(target) ?? [])]
  while (stack.length) {
    const cur = stack.pop() as string
    if (seen.has(cur)) continue
    seen.add(cur)
    stack.push(...(incoming.get(cur) ?? []))
  }
  return nodes.value
    .filter((n) => seen.has(n.id))
    .map((n) => ({
      key: n.id,
      type: n.data.nodeType,
      label: n.data.label !== n.id ? n.data.label : undefined,
    }))
})

/** 节点试跑的禁用原因：循环 / 并行 / 审批 / 子图内节点 / 上游含上述结构。 */
function previewBlockReasonFor(id: string): string | null {
  const node = nodes.value.find((n) => n.id === id)
  if (!node) return '节点不存在'
  return previewBlockReason({
    nodeType: node.data.nodeType,
    inSubgraph: inSubgraph.value,
    ancestorTypes: ancestorNodeTypes(nodes.value, edges.value, id),
  })
}

/** 节点卡片上的校验错误数量（含该节点子图内部的错误）。 */
function nodeIssueCount(id: string): number {
  return issues.value.filter((issue) => issueTargetsNode(issue, path.value, id)).length
}

function nodeIssueTitle(id: string): string | undefined {
  const list = issues.value.filter((issue) => issueTargetsNode(issue, path.value, id))
  if (!list.length) return undefined
  return list.map((i) => i.message).join('\n')
}

const selectedEdgeLabel = computed<string | null>(() => {
  const e = edges.value.find((x) => x.id === selectedEdgeId.value)
  return e ? `${e.source} → ${e.target}` : null
})

/** 选中连线的源节点：只有分支节点才允许给它挂 branch。 */
const selectedEdgeSource = computed(() => {
  const e = edges.value.find((x) => x.id === selectedEdgeId.value)
  if (!e) return null
  const n = nodes.value.find((x) => x.id === e.source)
  if (!n) return null
  return { type: n.data.nodeType, config: (n.data.config ?? {}) as Record<string, unknown> }
})

const edgeBranchOptions = computed<string[]>(() =>
  selectedEdgeSource.value ? branchOptions(selectedEdgeSource.value) : [],
)

const selectedEdgeBranch = computed<string>(() => {
  const e = edges.value.find((x) => x.id === selectedEdgeId.value)
  return typeof e?.label === 'string' ? e.label : ''
})

function setSelectedEdgeBranch(value: string): void {
  const current = edges.value.find((e) => e.id === selectedEdgeId.value)
  if (!current) return
  const source = nodes.value.find((n) => n.id === current.source)
  if (source && nodeRequiresBranch(source) && !value.trim()) {
    notice.value = '分支节点的出边必须选择分支，不能留空'
    return
  }
  const next = setEdgeBranch(edges.value, current.id, value)
  if (!next) {
    notice.value = `该分支名已被另一条连线占用：${value || '（默认）'}`
    return
  }
  const moved = next.find((e) => e.source === current.source && e.target === current.target)
  markHistoryKind('branch')
  edges.value = next
  selectedEdgeId.value = moved?.id ?? null
}

/** 选中连线来自分支节点却没有分支标签：选中条给出明确错误提示。 */
const selectedEdgeMissingBranch = computed(() => {
  const e = edges.value.find((x) => x.id === selectedEdgeId.value)
  return e ? edgeMissingBranch(nodes.value, e) : false
})

const pendingSourceNode = computed(() =>
  pendingConnection.value
    ? nodes.value.find((n) => n.id === pendingConnection.value?.source) ?? null
    : null,
)

const pendingBranchChoices = computed(() => {
  const source = pendingSourceNode.value
  if (!source) return []
  const replaceId = pendingConnection.value?.replaceEdgeId
  const used = new Set(
    edges.value
      .filter(
        (e) =>
          e.id !== replaceId &&
          e.source === source.id &&
          typeof e.label === 'string' &&
          e.label,
      )
      .map((e) => e.label as string),
  )
  return branchOptions({
    type: source.data.nodeType,
    config: (source.data.config ?? {}) as Record<string, unknown>,
  }).map((branch) => ({ branch, used: used.has(branch) }))
})

function beginBranchConnect(source: string, target: string, replaceEdgeId?: string): boolean {
  const node = nodes.value.find((n) => n.id === source)
  if (!node || !nodeRequiresBranch(node)) return false
  const options = branchOptions({
    type: node.data.nodeType,
    config: (node.data.config ?? {}) as Record<string, unknown>,
  })
  if (!options.length) {
    notice.value = `${node.data.nodeType} 节点还没有可用分支，请先在配置里添加分支`
    return true
  }
  pendingConnection.value = { source, target, ...(replaceEdgeId ? { replaceEdgeId } : {}) }
  applySelection([])
  selectedEdgeId.value = null
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
  return true
}

function choosePendingBranch(branch: string): void {
  const pending = pendingConnection.value
  if (!pending) return
  const baseEdges = pending.replaceEdgeId
    ? edges.value.filter((e) => e.id !== pending.replaceEdgeId)
    : edges.value
  const used = baseEdges.some((e) => e.source === pending.source && e.label === branch)
  if (used) {
    notice.value = `分支「${branch}」已经有出边，请先删除或改掉原有连线`
    return
  }
  const next = addEdge(baseEdges, pending.source, pending.target, branch)
  if (!next) {
    notice.value = `连线 ${pending.source} → ${pending.target}（${branch}）已存在`
    return
  }
  markHistoryKind(pending.replaceEdgeId ? 'reconnect' : 'connect')
  edges.value = next
  pendingConnection.value = null
  const created = next[next.length - 1]
  if (created) selectEdge(created.id)
}

function cancelPendingConnect(): void {
  pendingConnection.value = null
}

const hasStart = computed(() => nodes.value.some((n) => n.data.nodeType === 'start'))

function updateVariables(next: Record<string, VariableSpec>): void {
  if (!canEdit.value) return
  markHistoryKind('variables')
  variables.value = next
}

/** 模型清单：只影响配置抽屉的可选项与新建节点默认值，不参与 DSL 校验。 */
const modelCatalog = ref<{
  loaded: boolean
  configured: boolean
  defaultModel: string
  error: string | null
  models: string[]
  items?: ModelFactsDto[]
}>({ loaded: false, configured: false, defaultModel: '', error: null, models: [] })

/** 模型连接：LLM 节点可以选用某条连接托管的端点与密钥，而不是进程级 AF_LLM_*。 */
const llmConnections = ref<{
  id: string
  name: string
  models: string[]
  /** 上次探测到的能力字段；连接建得早时可能为空，界面退回按模型名推断。 */
  modelItems: ProbeModelItem[]
  defaultModel: string
}[]>([])

async function loadLlmConnections(): Promise<void> {
  try {
    const rows = await connectorApi.list()
    connectors.value = rows
    llmConnections.value = rows
      .filter((c) => c.type === 'LLM' && c.enabled)
      .map((c) => {
        const cfg = (c.config ?? {}) as LlmConnectionConfig
        const models = Array.isArray(cfg.models) ? cfg.models : []
        return {
          id: c.id,
          name: c.name,
          models,
          modelItems: Array.isArray(cfg.modelItems) ? cfg.modelItems : [],
          defaultModel: cfg.defaultModel ?? models[0] ?? '',
        }
      })
  } catch {
    // 连接列表拿不到只影响可选项，画布仍可用进程级模型
    llmConnections.value = []
    connectors.value = []
  }
}

async function loadWorkflowOptions(): Promise<void> {
  try {
    const page = await workflowApi.list({ limit: 100 })
    workflowOptions.value = (page.items ?? [])
      .filter((w) => w.id !== workflowId)
      .map((w) => ({ id: w.id, name: w.name }))
  } catch {
    // 子流程候选拿不到时仍允许手填 definitionId
    workflowOptions.value = []
  }
}

async function loadModelCatalog(): Promise<void> {
  try {
    const dto = await llmApi.models()
    modelCatalog.value = { loaded: true, ...dto }
  } catch (e) {
    // 清单拿不到不该阻断画布：抽屉会提示手填
    modelCatalog.value = {
      loaded: true,
      configured: false,
      defaultModel: '',
      error: e instanceof ApiError ? e.code : 'UNREACHABLE',
      models: [],
    }
  }
}

async function load(): Promise<void> {
  const detail = await workflowApi.detail(workflowId)
  def.value = detail.definition
draftChecksum = detail.definition.draftChecksum ?? null
  const dslText = detail.definition.draftDsl
    ?? detail.versions.find((v) => v.id === detail.definition.currentVersionId)?.dslJson
  if (dslText) {
    applyDsl(JSON.parse(dslText) as WorkflowDsl)
  }
}

function applyDsl(dsl: WorkflowDsl, options: { dirty?: boolean } = {}): void {
  rootDsl.value = dsl
  path.value = []
  loadLayer()
  if (options.dirty) {
    markDirty()
    scheduleSave()
  } else {
    if (saveTimer) {
      clearTimeout(saveTimer)
      saveTimer = null
    }
    lastSavedJson = JSON.stringify(toDsl())
    dirty.value = false
    saveState.value = 'saved'
  }
  // 初始装载 / 重新加载服务端草稿：把当前状态作为撤销栈基线。
  // dirty 应用（模板 / DSL 源码）则由 watch 把旧状态记入历史，可撤销。
  if (!options.dirty) resetHistory()
}

/** DSL 源码面板点击「应用」：立即视为未保存并触发保存，避免停留在伪「已保存」状态。 */
function applySourceDsl(dsl: WorkflowDsl): void {
  if (!canEdit.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  markHistoryKind('source')
  applyDsl(dsl, { dirty: true })
  void saveNow(true)
}

/** 从 rootDsl 重新装载当前层；路径失效（例如 JSON 里删掉了 body）时退回根层。 */
function loadLayer(options: { fit?: boolean } = {}): void {
  const base = rootDsl.value
  if (!base) return
  const graph = path.value.length
    ? readSubgraphPath(base, path.value)
    : { nodes: base.nodes, edges: base.edges }
  if (!graph) {
    path.value = []
    notice.value = '子图已不存在，已回到工作流根层'
    loadLayer(options)
    return
  }
  const flow = dslToFlow({ ...base, nodes: graph.nodes, edges: graph.edges })
  nodes.value = flow.nodes
  edges.value = flow.edges
  variables.value = base.variables ?? {}
  defaults.value = base.defaults ?? {}
  selectedKeys.value = []
  selectedEdgeId.value = null
  pendingConnection.value = null
  issues.value = validateDslLocal(toDsl())
  issuesOpen.value = false
  if (options.fit !== false) fitViewSoon()
}

interface Crumb {
  label: string
  /** 点击后保留的路径长度；等于当前长度即当前层。 */
  level: number
}

const crumbs = computed<Crumb[]>(() => {
  // 一层一个可点项：`loop_1.body` / `parallel_1.a`。节点 key 单独成项会让人以为
  // 「点 loop_1 能看节点本身」，但子图和节点的编辑面不是同一个，索性合成一项。
  const out: Crumb[] = [{ label: '工作流', level: 0 }]
  path.value.forEach((ref, i) => {
    out.push({
      label: ref.branch ? `${ref.nodeKey}.${ref.branch}` : `${ref.nodeKey}.body`,
      level: i + 1,
    })
  })
  return out
})

/** 进入子图：先把当前层写回根 DSL，再切换画布内容。 */
function enterSubgraph(ref: SubgraphRef): void {
  rootDsl.value = toDsl()
  const nextPath = [...path.value, ref]
  // 与前端即时校验、引擎发布校验同一口径：第 5 层不再进入，也不让它悄悄
  // 变成「能编辑但发布被拒」的数据。
  if (nextPath.length > MAX_SUBGRAPH_DEPTH) {
    notice.value = `子图最多嵌套 ${MAX_SUBGRAPH_DEPTH} 层，无法继续下钻`
    return
  }
  if (!readSubgraphPath(rootDsl.value, nextPath)) {
    notice.value = `子图 ${ref.nodeKey}${ref.branch ? `.${ref.branch}` : '.body'} 不可编辑（结构缺失）`
    return
  }
  path.value = nextPath
  sourceMode.value = false
  loadLayer()
}

/** 面包屑回上层：level 是目标路径长度。 */
function exitTo(level: number): void {
  if (level >= path.value.length) return
  rootDsl.value = toDsl()
  path.value = path.value.slice(0, level)
  loadLayer()
}

/** 当前层的可读标题，用于提示与空态文案。 */
const layerTitle = computed<string>(() => {
  if (!path.value.length) return '工作流根层'
  return path.value
    .map((ref) => (ref.branch ? `${ref.nodeKey}.${ref.branch}` : `${ref.nodeKey}.body`))
    .join(' > ')
})

let keyCounter = 0

/** 新建 llm 节点用哪套默认值：工作流默认模型 > 首条连接 > 服务端默认模型。 */
function newLlmDefaults(): { model?: string; connection: { id: string; defaultModel: string } | null } {
  const configured = defaults.value.llm
  if (configured?.model) {
    const connection = configured.connectionId
      ? llmConnections.value.find((c) => c.id === configured.connectionId) ?? null
      : null
    return { model: configured.model, connection }
  }
  return { connection: llmConnections.value[0] ?? null }
}

function addNode(type: NodeType, position?: { x: number; y: number }): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value
      ? '窄屏下画布为只读预览，请在较宽的屏幕上编辑'
      : '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  if (type === 'start' && inSubgraph.value) {
    notice.value = '子图内不能创建 start 节点：进入子图就是它的入口'
    return
  }
  if (type === 'start' && hasStart.value) {
    notice.value = 'start 节点只能有一个，请先删除多余的 start 再添加'
    return
  }
  // key 只需在本层唯一：不同子图里出现同名节点是合法的，不必和外层一起判重
  let key = `${type}_${++keyCounter}`
  while (nodes.value.some((n) => n.id === key)) key = `${type}_${++keyCounter}`
  const offset = nodes.value.length * 30
  const llmDefault = type === 'llm' || type === 'agent' ? newLlmDefaults() : null
  const config = newNodeConfig(
    type,
    llmDefault?.model ?? (type === 'llm' || type === 'agent' ? modelCatalog.value.defaultModel : undefined),
    llmDefault?.connection ?? null,
    type === 'retrieval' ? knowledgeBases.value[0]?.id : undefined,
  )
  // 工作流默认模型优先于连接自带的默认模型：连接只提供端点，模型按默认值来
  if (llmDefault?.model) {
    config.model = llmDefault.model
    config.connectionId = llmDefault.connection?.id
  }
  markHistoryKind('add')
  nodes.value = [
    ...nodes.value,
    {
      id: key,
      type: AF_NODE_TYPE,
      position: position
        ? { x: Math.round(position.x), y: Math.round(position.y) }
        : { x: 220 + offset, y: 140 + offset },
      data: {
        nodeType: type,
        label: key,
        config,
      },
    },
  ]
  selectNode(key)
}

/** 节点面板拖拽 / 画布松开鼠标：把节点落在松手位置（换算成画布坐标）。 */
function dropFlowPoint(event: DragEvent | MouseEvent): { x: number; y: number } {
  const store = flowStore.value
  if (store?.screenToFlowCoordinate) {
    try {
      const pos = store.screenToFlowCoordinate({ x: event.clientX, y: event.clientY })
      if (Number.isFinite(pos.x) && Number.isFinite(pos.y)) return pos
    } catch {
      // 退回到视口换算
    }
  }
  const rect = paneRef.value?.getBoundingClientRect?.() ?? { left: 0, top: 0 }
  const v = viewport.value
  const zoom = v.zoom || 1
  return {
    x: (event.clientX - rect.left - v.x) / zoom,
    y: (event.clientY - rect.top - v.y) / zoom,
  }
}

function onDragOver(event: DragEvent): void {
  if (!canvasEditable.value) return
  event.preventDefault()
  if (event.dataTransfer) event.dataTransfer.dropEffect = 'copy'
}

function onDropNode(event: DragEvent): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value
      ? '窄屏下画布为只读预览，请在较宽的屏幕上编辑'
      : '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  const raw = event.dataTransfer?.getData(NODE_DRAG_MIME)
    || event.dataTransfer?.getData('text/plain')
    || ''
  const type = raw as NodeType
  if (!(NODE_TYPES as readonly string[]).includes(type)) return
  event.preventDefault()
  addNode(type, dropFlowPoint(event))
}

function onConnect(conn: Connection): void {
  if (!canvasEditable.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能修改连线'
    return
  }
  const problem = connectionProblem(nodes.value, edges.value, conn, inSubgraph.value, {
    allowUnlabeledBranch: true,
  })
  if (problem) {
    notice.value = problem
    return
  }
  // 分支节点的出边必须先选分支，不再落一条无标签连线
  if (beginBranchConnect(conn.source, conn.target)) return
  markHistoryKind('connect')
  const next = addEdge(edges.value, conn.source, conn.target)
  if (!next) {
    notice.value = `连线 ${conn.source} → ${conn.target} 已存在`
    return
  }
  edges.value = next
}

/** 拖动连线端点改接到另一个节点；仍走同一套连线规则（分支、去重、起止限制）。 */
function onEdgeUpdate(payload: EdgeUpdateLike): void {
  if (!canvasEditable.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能修改连线'
    return
  }
  const oldId = payload.edge?.id
  const conn = payload.connection
  if (!oldId || !conn?.source || !conn?.target) return
  const old = edges.value.find((e) => e.id === oldId)
  if (!old) return
  const others = edges.value.filter((e) => e.id !== oldId)
  const sourceNode = nodes.value.find((n) => n.id === conn.source)
  if (!sourceNode) {
    notice.value = '连线的源节点不存在'
    return
  }
  let branch: string | undefined = typeof old.label === 'string' ? old.label : undefined
  if (nodeRequiresBranch(sourceNode)) {
    const options = branchOptions({
      type: sourceNode.data.nodeType,
      config: (sourceNode.data.config ?? {}) as Record<string, unknown>,
    })
    if (old.source !== conn.source && !(branch && options.includes(branch))) branch = undefined
    if (branch && options.length && !options.includes(branch)) {
      notice.value = `分支「${branch}」不在 ${sourceNode.data.nodeType} 节点的分支列表里`
      return
    }
    if (!branch) {
      // 改接到另一个分支节点：沿用「先选分支」流程，同时移除旧连线
      beginBranchConnect(conn.source, conn.target, oldId)
      return
    }
  } else {
    branch = undefined
  }
  const candidate = { source: conn.source, target: conn.target, branch }
  const problem = connectionProblem(nodes.value, others, candidate, inSubgraph.value, {
    allowUnlabeledBranch: false,
  })
  if (problem) {
    notice.value = problem
    return
  }
  const nextId = edgeId({ from: conn.source, to: conn.target, branch })
  if (others.some((e) => e.id === nextId)) {
    notice.value = '这条连线已经存在'
    return
  }
  markHistoryKind('reconnect')
  edges.value = edges.value.map((e) =>
    e.id === oldId
      ? {
          ...e,
          id: nextId,
          source: conn.source as string,
          target: conn.target as string,
          label: branch,
          selected: e.selected,
        }
      : e,
  )
  selectedEdgeId.value = nextId
  pendingConnection.value = null
}

/** 只有一条选中通道：选中节点或选中连线，二者互斥；节点支持多选。 */
function applySelection(ids: string[]): void {
  const unique = [...new Set(ids)].filter((id) => nodes.value.some((n) => n.id === id))
  selectedKeys.value = unique
  const want = new Set(unique)
  const changed = nodes.value.some((n) => {
    const flag = Boolean((n as FlowNodeLike & { selected?: boolean }).selected)
    return flag !== want.has(n.id)
  })
  if (changed) {
    nodes.value = nodes.value.map((n) => ({ ...n, selected: want.has(n.id) }))
  }
}

function selectNode(id: string): void {
  pendingConnection.value = null
  selectedEdgeId.value = null
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
  applySelection([id])
}

function selectEdge(id: string): void {
  pendingConnection.value = null
  selectedEdgeId.value = id
  applySelection([])
  edges.value = markSelectedEdge(edges.value, id)
}

function clearSelection(): void {
  pendingConnection.value = null
  selectedEdgeId.value = null
  applySelection([])
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
}

function onNodeClick(e: unknown): void {
  const payload = e as { node?: { id?: string }; event?: { ctrlKey?: boolean; metaKey?: boolean; shiftKey?: boolean } }
  const id = payload.node?.id
  if (!id) return
  const ev = payload.event
  if (ev && (ev.ctrlKey || ev.metaKey || ev.shiftKey)) {
    const set = new Set(selectedKeys.value)
    if (set.has(id)) set.delete(id)
    else set.add(id)
    pendingConnection.value = null
    selectedEdgeId.value = null
    if (edges.value.some((x) => x.selected)) edges.value = markSelectedEdge(edges.value, null)
    applySelection([...set])
    return
  }
  selectNode(id)
}

function onEdgeClick(e: unknown): void {
  const id = (e as { edge?: { id?: string } }).edge?.id
  if (id) selectEdge(id)
}

/** 框选结束后同步选中集合（Shift 拖拽框选由 Vue Flow 内部维护 selected 标记）。 */
function syncSelectionFromFlow(): void {
  const store = flowStore.value as unknown as {
    getSelectedNodes?: { value?: { id?: string }[] } | { id?: string }[]
  } | null
  const raw = store?.getSelectedNodes
  const list = Array.isArray(raw) ? raw : raw?.value
  if (Array.isArray(list)) {
    applySelection(list.map((n) => n.id).filter((id): id is string => typeof id === 'string'))
    if (selectedKeys.value.length) {
      selectedEdgeId.value = null
      pendingConnection.value = null
      if (edges.value.some((x) => x.selected)) edges.value = markSelectedEdge(edges.value, null)
    }
  }
}

function onNodeDragStart(): void {
  dragActive = true
  markHistoryKind('move')
}

function onNodeDragStop(): void {
  dragActive = false
  // 等最后一次 v-model 位置更新被 watch 收进历史后再结束合并窗口
  void nextTick(() => history.endCoalesce())
}

function updateNode(updated: DslNode): void {
  if (!canEdit.value) return
  markHistoryKind('config')
  nodes.value = nodes.value.map((n) => {
    if (n.id !== updated.key) return n
    const data = { ...n.data, label: updated.name ?? updated.key, config: updated.config }
    if (updated.timeoutMs !== undefined) {
      data.timeoutMs = updated.timeoutMs
    } else {
      delete data.timeoutMs
    }
    return { ...n, data }
  })
}

/** 节点卡片内联编辑：只改顶层字段，不重建节点，也不触碰嵌套结构。 */
function patchNodeConfig(id: string, patch: Record<string, unknown>): void {
  if (!canEdit.value) return
  markHistoryKind('config')
  nodes.value = nodes.value.map((n) =>
    n.id === id
      ? { ...n, data: { ...n.data, config: { ...(n.data.config ?? {}), ...patch } } }
      : n,
  )
}

/** 卡片上的「展开完整配置」把右侧抽屉带到该节点（抽屉与 DSL 视图保持原样）。 */
function openFullConfig(id: string): void {
  selectNode(id)
}

function currentModelLabel(id: string | null): string {
  if (!id) return ''
  const node = nodes.value.find((n) => n.id === id)
  return node ? displayModelName((node.data.config ?? {}) as Record<string, unknown>) : ''
}

/** 点卡片上的「模型」或抽屉里的快速入口，就地打开模型清单 + 连接向导。 */
function openModelHub(id: string): void {
  if (!canEdit.value) return
  modelHubFor.value = id
}

function closeModelHub(): void {
  modelHubFor.value = null
}

/** 向导验证通过：把 connectionId / model 写回节点，节点即刻可用，无需再去连接器页。 */
async function onModelConnected(result: ConnectModelResult): Promise<void> {
  const id = modelHubFor.value
  closeModelHub()
  if (id) {
    patchNodeConfig(id, {
      connectionId: result.connectorId,
      model: result.model,
      provider: 'openai-compatible',
    })
    await loadLlmConnections()
  }
  notice.value = result.warning
    ? `已接入「${result.name}」：${result.warning}`
    : `已接入「${result.name}」，节点模型 ${result.model} 立即可用`
}

/** 不建画布连接时，改用启动脚本注入的进程级端点（AF_LLM_*）。 */
function useBuiltinModel(): void {
  const id = modelHubFor.value
  closeModelHub()
  if (id) {
    patchNodeConfig(id, {
      connectionId: undefined,
      provider: 'openai-compatible',
      model: modelCatalog.value.defaultModel || 'deepseek-flash',
    })
    notice.value = '已改用进程默认端点（AF_LLM_*），调用走服务端配置的真实模型'
  }
}

function goConnectors(): void {
  closeModelHub()
  void router.push('/connectors')
}

/** 搜索落位：新建后按需自动接到落位前选中的节点，省掉一次手动连线。 */
function addFromSearch(type: NodeType, connect: boolean): void {
  const anchor = selectedKey.value
  addNode(type)
  const created = selectedKey.value
  if (connect && anchor && created && anchor !== created) {
    const problem = connectionProblem(
      nodes.value,
      edges.value,
      { source: anchor, target: created },
      inSubgraph.value,
      { allowUnlabeledBranch: true },
    )
    if (problem) {
      notice.value = problem
    } else if (!beginBranchConnect(anchor, created)) {
      markHistoryKind('connect')
      const next = addEdge(edges.value, anchor, created)
      if (next) edges.value = next
    }
  }
  searchOpen.value = false
}

function tidyLayout(): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value ? '窄屏下画布为只读预览' : '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  markHistoryKind('layout')
  nodes.value = autoLayout(nodes.value, edges.value)
  fitViewSoon()
  notice.value = '已按依赖层级整理布局'
}

function cloneNodeForClipboard(node: FlowNodeLike): FlowNodeLike {
  return {
    id: node.id,
    type: AF_NODE_TYPE,
    position: { x: node.position.x, y: node.position.y },
    data: {
      nodeType: node.data.nodeType,
      label: node.data.label,
      config: JSON.parse(JSON.stringify(node.data.config ?? {})) as Record<string, unknown>,
      ...(node.data.timeoutMs !== undefined ? { timeoutMs: node.data.timeoutMs } : {}),
      ...(node.data.retry !== undefined
        ? { retry: JSON.parse(JSON.stringify(node.data.retry)) as FlowNodeLike['data']['retry'] }
        : {}),
    },
  }
}

function copySelected(): void {
  const ids = selectedKeys.value.filter((id) => nodes.value.some((n) => n.id === id))
  if (!ids.length) {
    notice.value = '先选中节点再复制'
    return
  }
  const set = new Set(ids)
  clipboardNodes.value = nodes.value
    .filter((n) => set.has(n.id))
    .map((n) => cloneNodeForClipboard(n))
  clipboardEdges.value = edges.value
    .filter((e) => set.has(e.source) && set.has(e.target))
    .map((e) => ({
      id: e.id,
      source: e.source,
      target: e.target,
      ...(typeof e.label === 'string' ? { label: e.label } : {}),
    }))
  pasteCount = 0
  notice.value = ids.length === 1
    ? `已复制节点 ${ids[0]}`
    : `已复制 ${ids.length} 个节点和 ${clipboardEdges.value.length} 条连线`
}

function pasteNode(): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value
      ? '窄屏下画布为只读预览，请在较宽的屏幕上编辑'
      : '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  const sources = clipboardNodes.value
  if (!sources.length) {
    notice.value = '剪贴板里没有节点'
    return
  }
  const allowed = sources.filter((n) => n.data.nodeType !== 'start')
  if (!allowed.length) {
    notice.value = 'start 节点只能有一个，不能粘贴'
    return
  }
  const skippedStart = allowed.length !== sources.length
  markHistoryKind('paste')
  pasteCount += 1
  const delta = 48 * pasteCount
  const idMap = new Map<string, string>()
  const created: FlowNodeLike[] = []
  for (const source of allowed) {
    let key = `${source.data.nodeType}_${++keyCounter}`
    while (
      nodes.value.some((n) => n.id === key) ||
      [...idMap.values()].includes(key)
    ) {
      key = `${source.data.nodeType}_${++keyCounter}`
    }
    idMap.set(source.id, key)
    const clone = cloneNodeForClipboard(source)
    created.push({
      ...clone,
      id: key,
      position: { x: source.position.x + delta, y: source.position.y + delta },
      data: {
        ...clone.data,
        label: clone.data.label === source.id ? key : clone.data.label,
      },
    })
  }
  const createdEdges: CanvasEdge[] = []
  for (const e of clipboardEdges.value) {
    const source = idMap.get(e.source)
    const target = idMap.get(e.target)
    if (!source || !target) continue
    const label = typeof e.label === 'string' ? e.label : undefined
    const id = edgeId({ from: source, to: target, branch: label })
    if (createdEdges.some((x) => x.id === id)) continue
    createdEdges.push({ id, source, target, ...(label ? { label } : {}) })
  }
  nodes.value = [...nodes.value.map((n) => ({ ...n, selected: false })), ...created]
  edges.value = [...edges.value.map((e) => ({ ...e, selected: false })), ...createdEdges]
  applySelection(created.map((n) => n.id))
  selectedEdgeId.value = null
  notice.value = skippedStart
    ? `已粘贴 ${created.length} 个节点（start 节点只能有一个，已跳过）`
    : created.length === 1
      ? `已粘贴节点 ${created[0].id}`
      : `已粘贴 ${created.length} 个节点和 ${createdEdges.length} 条连线`
}

function onPaneDblClick(e: MouseEvent): void {
  const target = e.target as HTMLElement | null
  if (target?.classList?.contains('vue-flow__pane')) searchOpen.value = true
}

function openTemplates(): void {
  pendingTemplate.value = null
  templateOpen.value = true
}

function closeTemplates(): void {
  templateOpen.value = false
  pendingTemplate.value = null
}

/** 模板只替换草稿：已冻结/发布的版本是不可变的，不受影响。 */
async function confirmTemplate(): Promise<void> {
  if (!canEdit.value) return
  const template = pendingTemplate.value
  if (!template) return
  const dsl = JSON.parse(JSON.stringify(template.dsl)) as WorkflowDsl
  const conn = llmConnections.value[0]
  // 模板默认走进程级端点；若空间已有连接，则把整层 llm 节点挂到该连接。
  const bound = conn
    ? bindConnectionToLlmNodes(dsl, { id: conn.id, defaultModel: conn.defaultModel })
    : 0
  markHistoryKind('template')
  applyDsl(dsl, { dirty: true })
  // 应用模板以「草稿确实落盘」为前提：保存失败时保留提示与未保存状态，不关闭弹窗
  if (!(await saveNow(true))) return
  closeTemplates()
  notice.value = bound
    ? `已应用模板「${template.name}」，并把 ${bound} 个 llm 节点接到「${conn?.name}」`
    : `已应用模板「${template.name}」，草稿已保存；模型走进程默认端点（AF_LLM_*）`
  fitViewSoon()
}

function removeNode(key: string): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value ? '窄屏下画布为只读预览' : '当前账号没有此操作权限：只读成员不能删除节点'
    return
  }
  // 整图必须留一个 end 收口；子图不受此限（出口由上层 loop / parallel 决定）。
  const reason = subgraphRemovalError(
    {
      nodes: nodes.value.map((n) => ({
        key: n.id,
        type: n.data.nodeType,
        config: n.data.config ?? {},
      })),
      edges: [],
    },
    key,
    !inSubgraph.value,
  )
  if (reason) {
    notice.value = reason
    return
  }
  markHistoryKind('delete')
  const next = removeNodeOp(nodes.value, edges.value, key)
  nodes.value = next.nodes
  edges.value = next.edges
  applySelection(selectedKeys.value.filter((id) => id !== key))
  if (selectedEdgeId.value && !edges.value.some((e) => e.id === selectedEdgeId.value)) {
    selectedEdgeId.value = null
  }
}

/** 批量删除选中的多个节点；整图至少保留一个 end。 */
function removeSelectedNodes(): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value ? '窄屏下画布为只读预览' : '当前账号没有此操作权限：只读成员不能删除节点'
    return
  }
  const ids = selectedKeys.value.filter((id) => nodes.value.some((n) => n.id === id))
  if (!ids.length) return
  if (ids.length === 1) {
    removeNode(ids[0])
    return
  }
  if (!inSubgraph.value) {
    const remainingEnds = nodes.value.filter(
      (n) => n.data.nodeType === 'end' && !ids.includes(n.id),
    ).length
    if (remainingEnds === 0) {
      notice.value = '整图至少要保留一个 end 节点：先新增一个 end，再删除这些节点'
      return
    }
  }
  markHistoryKind('delete')
  let nextNodes = nodes.value
  let nextEdges: CanvasEdge[] = edges.value
  for (const id of ids) {
    const next = removeNodeOp(nextNodes, nextEdges, id)
    nextNodes = next.nodes
    nextEdges = next.edges
  }
  nodes.value = nextNodes
  edges.value = nextEdges
  applySelection([])
  if (selectedEdgeId.value && !edges.value.some((e) => e.id === selectedEdgeId.value)) {
    selectedEdgeId.value = null
  }
  notice.value = `已删除 ${ids.length} 个节点`
}

function removeEdge(id: string): void {
  if (!canvasEditable.value) {
    notice.value = narrow.value ? '窄屏下画布为只读预览' : '当前账号没有此操作权限：只读成员不能删除连线'
    return
  }
  markHistoryKind('delete')
  edges.value = removeEdgeOp(edges.value, id)
  if (selectedEdgeId.value === id) selectedEdgeId.value = null
}

/** 选中条上的删除入口：连线优先于节点（两者互斥，此处只做兜底）。 */
function removeSelected(): void {
  if (selectedEdgeId.value) removeEdge(selectedEdgeId.value)
  else if (selectedKeys.value.length > 1) removeSelectedNodes()
  else if (selectedKey.value) removeNode(selectedKey.value)
}

// ---------- 自动保存（防抖 1s） ----------

function dslSnapshot(): string {
  return JSON.stringify(toDsl())
}

function markDirty(): void {
  dirty.value = true
  if (saveState.value !== 'saving') saveState.value = 'dirty'
}

function scheduleSave(): void {
  if (draftConflict.value) return
  if (saveTimer) clearTimeout(saveTimer)
  saveTimer = setTimeout(() => {
    saveTimer = null
    void saveNow()
  }, 1000)
}

function isDraftConflict(e: unknown): e is ApiError {
  return e instanceof ApiError && e.code === 'WF-DRAFT-CONFLICT-001'
}

function handleDraftConflict(e: ApiError): void {
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  dirty.value = true
  saveState.value = 'error'
  draftConflict.value = { currentChecksum: e.currentChecksum ?? null }
  error.value = null
}

/**
 * 保存草稿：本地有服务端校验值时带 If-Match，旧版后端会忽略该头保持覆盖行为；
 * 新版后端发现冲突返回 409 WF-DRAFT-CONFLICT-001，此时绝不覆盖服务端草稿。
 */
async function persistDraft(dsl: WorkflowDsl): Promise<{ ok: boolean; checksum: string }> {
  const saved = draftChecksum
    ? await workflowApi.saveDraft(workflowId, dsl, draftChecksum)
    : await workflowApi.saveDraft(workflowId, dsl)
  if (saved?.checksum) draftChecksum = saved.checksum
  return saved
}

/** 保存当前草稿；返回是否确实落盘。force 用于冻结/发布/运行/手动保存等必须确认的动作。 */
function saveNow(force = false): Promise<boolean> {
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  if (draftConflict.value) return Promise.resolve(false)
  const task = saveQueue.then(
    () => performSave(force),
    () => performSave(force),
  )
  saveQueue = task.then(() => true, () => false)
  return task
}

async function performSave(force: boolean): Promise<boolean> {
  if (draftConflict.value) return false
  const dsl = toDsl()
  const snapshot = JSON.stringify(dsl)
  issues.value = validateDslLocal(dsl)
  if (!force && snapshot === lastSavedJson) {
    dirty.value = false
    if (saveState.value !== 'saving') saveState.value = 'saved'
    return true
  }
  saveState.value = 'saving'
  error.value = null
  errorFields.value = []
  try {
    await persistDraft(dsl)
    lastSavedJson = snapshot
    const remaining = dslSnapshot() !== lastSavedJson
    dirty.value = remaining
    if (remaining) {
      saveState.value = 'dirty'
      scheduleSave()
    } else {
      saveState.value = 'saved'
    }
    return true
  } catch (e) {
    dirty.value = true
    saveState.value = 'error'
    if (isDraftConflict(e)) {
      handleDraftConflict(e)
    } else {
      if (e instanceof ApiError && e.fieldErrors.length) {
        errorFields.value = e.fieldErrors.map((f) => ({ field: f.field, message: f.message }))
        issues.value = e.fieldErrors.map((f) => ({
          ...(f.field && f.field !== '-' ? { nodeKey: f.field } : {}),
          message: f.message,
        }))
      }
      const described = describeError(e)
      if (described.fields.length) {
        // 字段级错误在下方列表逐条完整展示，这里不再重复拼进一句话
        error.value = described.hint ? `${described.text}，${described.hint}` : described.text
      } else {
        error.value = described.detail
          ? `${described.text}：${described.detail}`
          : (described.hint ? `${described.text}，${described.hint}` : described.text)
      }
    }
    return false
  }
}

async function reloadServerDraft(): Promise<void> {
  error.value = null
  notice.value = null
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  try {
    await load()
    draftConflict.value = null
    dirty.value = false
    saveState.value = 'saved'
    notice.value = '已重新加载服务端版本，本地未保存的改动已丢弃'
  } catch (e) {
    saveState.value = 'error'
    error.value = errorText(e)
  }
}

/** 冲突时保留本地改动：新建一条工作流写入当前草稿，再跳转过去继续编辑。 */
async function saveAsNewWorkflow(): Promise<void> {
  if (!draftConflict.value) return
  busy.value = true
  error.value = null
  notice.value = null
  const dsl = toDsl()
  try {
    const created = await workflowApi.create(`${def.value?.name ?? '未命名工作流'}（副本）`)
    await workflowApi.saveDraft(created.id, dsl)
    draftConflict.value = null
    void router.push({ name: 'editor', params: { id: created.id } })
  } catch (e) {
    error.value = errorText(e)
  } finally {
    busy.value = false
  }
}

watch(
  [nodes, edges, variables, defaults],
  () => {
    if (suppressWatch) return
    const snap = snapshotState()
    const kind = dragActive ? 'move' : (pendingHistoryKind ?? 'edit')
    pendingHistoryKind = null
    history.record(snap, kind, { forceCoalesce: dragActive })
    syncHistoryFlags()
    const dsl = toDsl()
    issues.value = validateDslLocal(dsl)
    if (draftConflict.value) return
    if (JSON.stringify(dsl) === lastSavedJson) {
      if (saveState.value !== 'saving') {
        dirty.value = false
        saveState.value = 'saved'
      }
      if (saveTimer) {
        clearTimeout(saveTimer)
        saveTimer = null
      }
      return
    }
    markDirty()
    scheduleSave()
  },
  { deep: true },
)

/** 撤销 / 重做：恢复整份 DSL 与当时所在的子图层，恢复后的状态不会再次进入历史。 */
function applyHistoryState(raw: string): void {
  let parsed: { dsl?: WorkflowDsl; path?: SubgraphRef[] }
  try {
    parsed = JSON.parse(raw) as { dsl?: WorkflowDsl; path?: SubgraphRef[] }
  } catch {
    return
  }
  if (!parsed.dsl) return
  rootDsl.value = parsed.dsl
  const targetPath = Array.isArray(parsed.path) ? parsed.path : []
  path.value =
    targetPath.length > 0 && readSubgraphPath(parsed.dsl, targetPath) ? targetPath : []
  pendingConnection.value = null
  selectedEdgeId.value = null
  loadLayer({ fit: false })
  const actual = snapshotState()
  if (actual !== raw) history.reset(actual)
  syncHistoryFlags()
}

function undo(): void {
  if (!canvasEditable.value) return
  const target = history.undo()
  syncHistoryFlags()
  if (!target) return
  applyHistoryState(target)
  notice.value = '已撤销上一步操作'
}

function redo(): void {
  if (!canvasEditable.value) return
  const target = history.redo()
  syncHistoryFlags()
  if (!target) return
  applyHistoryState(target)
  notice.value = '已重做'
}

function focusNodeOnCanvas(ids: string[]): void {
  if (!ids.length) return
  void nextTick(() => {
    requestAnimationFrame(() => {
      try {
        if (flowStore.value?.fitView) {
          void flowStore.value.fitView({ padding: 0.4, nodes: ids, duration: 200 })
        } else {
          void flowRef.value?.fitView?.({ padding: 0.25 })
        }
      } catch {
        // 视口不可用时不影响选中
      }
    })
  })
}

/** 点击校验问题：进入对应子图层，选中节点或连线并居中显示。 */
function locateIssue(issue: ValidationIssue): void {
  const dsl = toDsl()
  rootDsl.value = dsl
  const target = resolveIssueTarget(dsl, issue)
  const samePath =
    target.path.length === path.value.length &&
    target.path.every((ref, i) => {
      const cur = path.value[i]
      return cur && cur.nodeKey === ref.nodeKey && (cur.branch ?? '') === (ref.branch ?? '')
    })
  if (!samePath) {
    if (target.path.length && readSubgraphPath(dsl, target.path)) {
      path.value = target.path
      loadLayer({ fit: false })
    } else if (path.value.length) {
      path.value = []
      loadLayer({ fit: false })
    }
  }
  const focusIds: string[] = []
  if (target.nodeKey && nodes.value.some((n) => n.id === target.nodeKey)) {
    selectNode(target.nodeKey)
    focusIds.push(target.nodeKey)
  }
  if (target.edge) {
    const exactId = edgeId({
      from: target.edge.from,
      to: target.edge.to,
      branch: target.edge.branch,
    })
    const edge =
      edges.value.find((e) => e.id === exactId) ??
      edges.value.find((e) => e.source === target.edge?.from && e.target === target.edge?.to)
    if (edge) {
      selectEdge(edge.id)
      focusIds.push(edge.source, edge.target)
    } else if (!target.nodeKey) {
      const source = nodes.value.find((n) => n.id === target.edge?.from)
      if (source) {
        selectNode(source.id)
        focusIds.push(source.id)
      }
    }
  }
  issuesOpen.value = false
  focusNodeOnCanvas(focusIds)
}

function isTextEntry(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null
  if (!el) return false
  const tag = el.tagName
  return (
    tag === 'INPUT' ||
    tag === 'TEXTAREA' ||
    tag === 'SELECT' ||
    el.isContentEditable === true
  )
}

function onKeydown(e: KeyboardEvent): void {
  if (!canvasEditable.value) {
    if (e.key === 'Escape') clearSelection()
    return
  }
  if (defaultsOpen.value) {
    if (e.key === 'Escape') defaultsOpen.value = false
    return
  }
  if (previewKey.value) {
    if (e.key === 'Escape') previewKey.value = null
    return
  }
  if (modelHubFor.value) {
    if (e.key === 'Escape') closeModelHub()
    return
  }
  if (searchOpen.value) {
    if (e.key === 'Escape') searchOpen.value = false
    return
  }
  if (templateOpen.value) {
    if (e.key === 'Escape') closeTemplates()
    return
  }
  if (runDialog.value) {
    if (e.key === 'Escape') runDialog.value = false
    return
  }
  const mod = e.ctrlKey || e.metaKey
  const key = e.key.toLowerCase()
  if (mod && key === 's') {
    e.preventDefault()
    void saveNow(true)
  } else if (mod && key === 'z' && !isTextEntry(e.target)) {
    e.preventDefault()
    if (e.shiftKey) redo()
    else undo()
  } else if (mod && key === 'y' && !isTextEntry(e.target)) {
    e.preventDefault()
    redo()
  } else if (mod && key === 'c' && !isTextEntry(e.target)) {
    e.preventDefault()
    copySelected()
  } else if (mod && key === 'v' && !isTextEntry(e.target)) {
    e.preventDefault()
    pasteNode()
  } else if (mod && key === 'a' && !isTextEntry(e.target)) {
    e.preventDefault()
    applySelection(nodes.value.map((n) => n.id))
  } else if (e.key === ' ' && !isTextEntry(e.target)) {
    e.preventDefault()
    searchOpen.value = true
  } else if (e.key === 'Escape') {
    if (pendingConnection.value) cancelPendingConnect()
    if (issuesOpen.value) issuesOpen.value = false
    clearSelection()
    sourceMode.value = false
  } else if (e.key === 'Delete' || e.key === 'Backspace') {
    if (isTextEntry(e.target)) return
    if (selectedEdgeId.value) {
      e.preventDefault()
      removeEdge(selectedEdgeId.value)
    } else if (selectedKeys.value.length > 1) {
      e.preventDefault()
      removeSelectedNodes()
    } else if (selectedKey.value) {
      e.preventDefault()
      removeNode(selectedKey.value)
    }
  }
}

async function freeze(): Promise<string | null> {
  if (!canEdit.value) {
    error.value = '当前账号没有此操作权限：只读成员不能冻结版本'
    return null
  }
  busy.value = true
  error.value = null
  notice.value = null
  try {
// 冻结的是服务端草稿：保存失败或未完成时绝不继续，避免冻结上一版合法草稿
    if (!(await saveNow(true))) return null
    const version = await workflowApi.freeze(workflowId)
    notice.value = `已冻结版本 v${version.versionNo}`
    await load()
    return version.id
  } catch (e) {
    error.value = errorText(e)
    return null
  } finally {
    busy.value = false
  }
}

async function freezeAndPublish(): Promise<void> {
  if (!canEdit.value) {
    error.value = '当前账号没有此操作权限：只读成员不能发布版本'
    return
  }
  if (!canPublish.value) {
    error.value = '仅空间管理员可以发布版本'
    return
  }
  const versionId = await freeze()
  if (!versionId) return
  busy.value = true
  try {
    await workflowApi.publish(workflowId, versionId)
    notice.value = '已发布为当前版本'
    await load()
  } catch (e) {
    error.value = errorText(e)
  } finally {
    busy.value = false
  }
}

function openRunDialog(): void {
  if (!canEdit.value) {
    error.value = '当前账号没有此操作权限：只读成员不能运行工作流'
    return
  }
  issues.value = validateDslLocal(toDsl())
  runVariables.value = initialVariables(variables.value)
  runDialog.value = true
}

/** 试跑面板：把卡片 / 抽屉上的入口收敛到同一个状态，面板关闭即清空。 */
function openPreview(key: string): void {
  if (!canvasEditable.value) return
  const reason = previewBlockReasonFor(key)
  if (reason) {
    notice.value = reason
    return
  }
  previewKey.value = key
}

const previewNode = computed(() => {
  const node = nodes.value.find((n) => n.id === previewKey.value)
  return node ? { key: node.id, type: node.data.nodeType } : null
})

const llmNodeCount = computed(() => nodes.value.filter((n) => n.data.nodeType === 'llm').length)

/** 保存默认模型：可选同步到现有节点，避免节点一多就漏配。 */
function saveDefaults(payload: { llm: LlmDefaults; applyAll: boolean }): void {
  if (!canEdit.value) return
  defaultsOpen.value = false
  defaults.value = { ...defaults.value, llm: payload.llm }
  let applied = 0
  if (payload.applyAll) {
    for (const node of nodes.value) {
      if (node.data.nodeType !== 'llm') continue
      patchNodeConfig(node.id, {
        connectionId: payload.llm.connectionId,
        provider: 'openai-compatible',
        ...(payload.llm.model ? { model: payload.llm.model } : {}),
      })
      applied += 1
    }
  }
  notice.value = applied
    ? `默认模型已保存，并应用到 ${applied} 个 llm 节点`
    : '默认模型已保存，新建 llm 节点会继承它'
}

/**
 * 引擎只认版本快照：触发时不带 versionId 会跑「已发布版本」而不是画布当前草稿。
 * 这正是「向导接完模型、运行仍是 mock 文本」的根因。
 * 这里把草稿冻结成（或复用）一个版本快照并显式传 versionId：
 * 不改已发布版本、不走灰度分流、同内容不重复冻结。
 */
async function draftRunVersionId(checksum: string | undefined): Promise<string | undefined> {
  const detail = await workflowApi.detail(workflowId)
  const published = detail.versions.find((v) => v.id === detail.definition.currentVersionId)
  if (checksum && published?.dslChecksum === checksum) return undefined
  if (checksum) {
    const reused = detail.versions.find((v) => v.dslChecksum === checksum)
    if (reused) return reused.id
  }
  const version = await workflowApi.freeze(workflowId)
  return version.id
}

async function run(): Promise<void> {
  if (runMissing.value.length) {
    error.value = `必填项还没填：${runMissing.value.join('、')}`
    return
  }
  const localIssues = validateDslLocal(toDsl())
  issues.value = localIssues
  if (localIssues.length) {
    error.value = `还有 ${localIssues.length} 处校验问题，修复后才能运行：${localIssues[0].message}`
    return
  }
  busy.value = true
  error.value = null
  try {
    const variables = runVariables.value
if (!(await saveNow(true))) return
    const versionId = await draftRunVersionId(draftChecksum ?? undefined)
    const result = await executionApi.trigger(workflowId, {
      idempotencyKey: crypto.randomUUID(),
      ...(versionId ? { versionId } : {}),
      variables,
    })
    void router.push({ name: 'execution-detail', params: { id: result.executionId } })
  } catch (e) {
    if (isDraftConflict(e)) {
      handleDraftConflict(e)
    } else {
      error.value = errorText(e)
    }
  } finally {
    busy.value = false
  }
}

/** 关闭标签页 / 刷新 / 跳转前：有未保存修改时交给浏览器弹出离开确认。 */
function onBeforeUnload(e: BeforeUnloadEvent): void {
  if (!dirty.value) return
  e.preventDefault()
  e.returnValue = ''
}

let removeRouteGuard: (() => void) | null = null

function installRouteLeaveGuard(): void {
  // 通过 router.beforeEach 而不是 onBeforeRouteLeave：既能在真实路由中拦截跳转，
  // 也兼容只 mock 了 useRouter 的现有页面/组件测试。
  const maybeGuard = router as typeof router & {
    beforeEach?: (guard: () => boolean | void) => unknown
  }
  if (typeof maybeGuard.beforeEach !== 'function') return
  const off = maybeGuard.beforeEach(() => {
    if (!dirty.value) return true
    return window.confirm('当前有未保存的修改，确定离开吗？')
  })
  if (typeof off === 'function') removeRouteGuard = off as () => void
}

function onboarded(): boolean {
  try {
    return window.localStorage.getItem(ONBOARD_KEY) === '1'
  } catch {
    return true
  }
}

function finishOnboarding(openTemplate = false): void {
  try {
    window.localStorage.setItem(ONBOARD_KEY, '1')
  } catch {
    // 隐私模式 / 无存储时只在本次会话关闭
  }
  onboardOpen.value = false
  onboardStep.value = 0
  if (openTemplate) openTemplates()
}

function syncViewportLayout(): void {
  if (typeof window !== 'undefined') {
    narrow.value = window.innerWidth < 900
  }
  const el = paneRef.value
  if (el) {
    paneSize.value = { width: el.clientWidth || 0, height: el.clientHeight || 0 }
  }
}

function onFlowInit(instance: FlowStoreLike): void {
  flowStore.value = instance
  syncViewportLayout()
  const maybeViewport = (instance as unknown as { viewport?: unknown }).viewport
  const raw =
    maybeViewport && typeof maybeViewport === 'object' && 'value' in maybeViewport
      ? (maybeViewport as { value?: unknown }).value
      : maybeViewport
  const v = raw as { x?: unknown; y?: unknown; zoom?: unknown } | null | undefined
  if (
    v &&
    typeof v.x === 'number' &&
    typeof v.y === 'number' &&
    typeof v.zoom === 'number'
  ) {
    viewport.value = { x: v.x, y: v.y, zoom: v.zoom }
  }
}

function onFlowMove(payload: { flowTransform?: { x: number; y: number; zoom: number } }): void {
  const t = payload?.flowTransform
  if (t && typeof t.x === 'number' && typeof t.y === 'number' && typeof t.zoom === 'number') {
    viewport.value = { x: t.x, y: t.y, zoom: t.zoom }
  }
  syncViewportLayout()
}

function onMinimapNavigate(point: { x: number; y: number }): void {
  const store = flowStore.value
  if (store?.setCenter) {
    try {
      store.setCenter(point.x, point.y, {
        zoom: Math.max(viewport.value.zoom || 1, 0.6),
        duration: 150,
      })
      return
    } catch {
      // 回退到 fitView
    }
  }
  fitViewSoon()
}

/** 从执行详情「从失败的节点开始调试」跳转而来：定位节点并按需打开试跑。 */
function focusRequestedFromQuery(): void {
  const query = (route.query ?? {}) as Record<string, unknown>
  const rawNode = Array.isArray(query.node) ? query.node[0] : query.node
  if (typeof rawNode !== 'string' || !rawNode) return
  const wantPreview = query.preview === '1' || query.preview === 'true'
  const dsl = rootDsl.value
  if (!dsl) return
  const target = resolveExecutionNodeKey(dsl, rawNode)
  if (!target) {
    notice.value = `当前草稿里找不到节点 ${rawNode}（可能已被修改或删除）`
    return
  }
  rootDsl.value = toDsl()
  if (target.path.length) {
    if (readSubgraphPath(rootDsl.value, target.path)) {
      path.value = target.path
      loadLayer({ fit: false })
    }
  } else if (path.value.length) {
    path.value = []
    loadLayer({ fit: false })
  }
  if (!nodes.value.some((n) => n.id === target.nodeKey)) {
    notice.value = `当前草稿里找不到节点 ${target.nodeKey}（可能已被修改或删除）`
    return
  }
  selectNode(target.nodeKey)
  focusNodeOnCanvas([target.nodeKey])
  if (!wantPreview) {
    notice.value = `已定位到节点 ${target.nodeKey}`
    return
  }
  const reason = previewBlockReasonFor(target.nodeKey)
  if (reason) {
    notice.value = `已定位到节点 ${target.nodeKey}；${reason}`
  } else {
    previewKey.value = target.nodeKey
  }
}

onMounted(async () => {
  syncViewportLayout()
  window.addEventListener('resize', syncViewportLayout)
  void loadModelCatalog()
  void loadLlmConnections()
  void loadKnowledgeBases()
  void loadWorkflowOptions()
  try {
    await load()
  } catch (e) {
    error.value = errorText(e)
  } finally {
    // 首屏装载同步写完 lastSavedJson 后立即放开监听：无需等定时器，后续任何改动都能马上标记未保存
    suppressWatch = false
  }
  window.addEventListener('keydown', onKeydown)
  window.addEventListener('beforeunload', onBeforeUnload)
  installRouteLeaveGuard()
  // 新用户第一次进入空白画布时给一个简短引导；已有内容的流程不打断
  if (canEdit.value && !narrow.value && !nodes.value.length && !onboarded()) {
    onboardOpen.value = true
  }
  focusRequestedFromQuery()
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('beforeunload', onBeforeUnload)
  window.removeEventListener('resize', syncViewportLayout)
  removeRouteGuard?.()
  removeRouteGuard = null
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  if (fitPendingTimer !== null) {
    clearTimeout(fitPendingTimer)
    fitPendingTimer = null
  }
  // 离开页面前尽量再落一次盘；失败时组件已卸载，无法再提示
  if (dirty.value) void saveNow()
})
</script>

<template>
  <div style="display: flex; flex-direction: column; height: 100%">
    <div
      class="af-topbar af-canvas-topbar"
      style="border-bottom: 1px solid var(--af-border)"
    >
      <router-link
        to="/workflows"
        class="af-dim"
      >← 列表</router-link>
      <strong>{{ def?.name ?? '…' }}</strong>
      <span
        class="af-status"
        :class="{ 'af-status--running': def?.status === 'PUBLISHED' }"
      >
        {{ def?.status ?? '…' }}
      </span>
      <button
        class="af-btn af-btn--sm"
        :class="{ 'af-danger': issues.length > 0 }"
        :disabled="!issues.length"
        :title="issues.length ? '点开查看全部校验问题并定位' : '当前没有校验问题'"
        :aria-expanded="issuesOpen"
        @click="issuesOpen = !issuesOpen"
      >
        <span class="mono">{{ issues.length ? `${issues.length} 处校验问题` : '校验通过' }}</span>
      </button>
      <div class="af-spacer" />
      <span
        class="af-faint mono"
        style="font-size: 11px"
        :title="dirty ? '当前修改尚未保存到服务端' : undefined"
      >
        {{ saveLabel }}
      </span>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '撤销上一步（Ctrl+Z）' : editDisabledTitle"
        :disabled="!canvasEditable || !canUndo"
        @click="undo"
      >
        撤销
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '重做（Ctrl+Shift+Z）' : editDisabledTitle"
        :disabled="!canvasEditable || !canRedo"
        @click="redo"
      >
        重做
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '从常用流程骨架开始' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="openTemplates"
      >
        模板
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '新建 llm / agent 节点继承的模型' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="defaultsOpen = true"
      >
        默认模型
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '双击画布或按空格唤起' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="searchOpen = true"
      >
        搜索节点
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '按依赖层级自动排布' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="tidyLayout"
      >
        整理布局
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? 'Ctrl+C 复制选中节点（可多选）' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="copySelected"
      >
        复制
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? 'Ctrl+V 粘贴（含节点间的连线）' : editDisabledTitle"
        :disabled="!canvasEditable"
        @click="pasteNode"
      >
        粘贴
      </button>
      <button
        class="af-btn af-btn--sm"
        :title="canvasEditable ? '查看 / 编辑当前草稿的 DSL JSON' : '只读成员不能编辑 DSL'"
        :disabled="!canvasEditable"
        @click="sourceMode = !sourceMode"
      >
        DSL
      </button>
      <router-link :to="{ name: 'versions', params: { id: workflowId } }">
        <button class="af-btn af-btn--sm">版本</button>
      </router-link>
      <router-link :to="{ name: 'triggers', params: { id: workflowId } }">
        <button
          class="af-btn af-btn--sm"
          title="Webhook 与定时触发"
        >触发</button>
      </router-link>
      <button
        class="af-btn af-btn--sm"
        title="查看三步上手引导与可直接运行的示例模板"
        @click="onboardStep = 0; onboardOpen = true"
      >
        新手引导
      </button>
      <span
        v-if="canEdit && !canPublish"
        class="af-faint"
        style="font-size: 11px"
        title="发布类操作需要空间管理员角色"
      >发布需管理员</span>
      <button
        class="af-btn af-btn--sm"
        :disabled="busy || !canvasEditable"
        :title="!canvasEditable ? editDisabledTitle : undefined"
        @click="freeze"
      >
        冻结版本
      </button>
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="busy || !canvasEditable || !canPublish"
        :title="!canPublish ? publishDisabledTitle : !canvasEditable ? editDisabledTitle : undefined"
        @click="freezeAndPublish"
      >
        冻结并发布
      </button>
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="busy || !canvasEditable"
        :title="!canvasEditable ? runDisabledTitle : undefined"
        @click="openRunDialog"
      >
        运行
      </button>
    </div>

    <div
      v-if="narrow"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">窄屏只读预览</span> · 画布在较窄的屏幕上仅提供查看；编辑、试跑、运行与发布请在更宽的屏幕上进行。
    </div>

    <div
      v-if="isViewer"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">只读成员</span> · 当前为只读成员：可以查看画布，不能编辑、冻结、发布或运行；需要编辑权限才能修改工作流。
    </div>

    <div
      v-if="inSubgraph"
      class="af-breadcrumb"
    >
      <template
        v-for="(crumb, i) in crumbs"
        :key="`${crumb.label}-${crumb.level}`"
      >
        <span
          v-if="i"
          class="af-faint"
        >›</span>
        <button
          class="af-btn af-btn--sm"
          :class="{ 'af-btn--primary': crumb.level === path.length }"
          :disabled="crumb.level === path.length"
          :title="crumb.level === path.length ? '当前所在层' : '回到这一层'"
          @click="exitTo(crumb.level)"
        >
          {{ crumb.label }}
        </button>
      </template>
      <span
        class="af-faint"
        style="font-size: 11px"
      >子图：没有 start，出口由上层节点收口</span>
      <div class="af-spacer" />
      <span
        class="mono af-faint"
        style="font-size: 11px"
      >{{ layerTitle }}</span>
    </div>

    <div
      v-if="draftConflict"
      class="af-panel af-conflict"
      role="alert"
    >
      <strong class="af-danger">草稿已被他人在别处修改</strong>
      <div
        class="af-faint"
        style="margin-top: 4px; font-size: 12px; line-height: 1.6"
      >
        当前本地改动尚未保存，不会覆盖服务端版本。可以重新加载服务端版本（丢弃本地改动），
        或把本地草稿另存为新工作流。
      </div>
      <div style="display: flex; gap: 8px; margin-top: 10px; flex-wrap: wrap">
        <button
          class="af-btn af-btn--sm af-btn--primary"
          :disabled="busy"
          @click="reloadServerDraft"
        >
          重新加载服务端版本
        </button>
        <button
          class="af-btn af-btn--sm"
          :disabled="busy"
          @click="saveAsNewWorkflow"
        >
          另存为新工作流
        </button>
      </div>
    </div>

    <div
      v-if="error"
      class="af-error-box"
      style="margin: 8px 12px 0"
    >
      <div>{{ error }}</div>
      <ul
        v-if="errorFields.length"
        class="af-field-errors"
      >
        <li
          v-for="(f, i) in errorFields"
          :key="`${f.field}-${i}`"
        >
          <span
            v-if="f.field && f.field !== '-'"
            class="mono af-field-errors__field"
          >{{ f.field }}</span>
          {{ f.message }}
        </li>
      </ul>
    </div>
    <div
      v-if="notice"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">{{ notice }}</span>
    </div>

    <div
      v-if="legacyState?.blocked"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; border-color: var(--af-accent-border); font-size: 12px; line-height: 1.6"
    >
      <span class="af-accent">旧版配置</span> · {{ legacyState.summary }}
      <template v-if="canEdit">
        <button
          v-if="llmConnections.length"
          class="af-btn af-btn--sm af-btn--primary"
          style="margin-left: 8px"
          @click="applyConnectionToAllLlm"
        >
          一键切到「{{ llmConnections[0].name }}」
        </button>
        <button
          class="af-btn af-btn--sm"
          style="margin-left: 8px"
          @click="quickConnectDemoModel"
        >
          接入真实模型
        </button>
        <button
          class="af-btn af-btn--sm"
          style="margin-left: 6px"
          @click="goKnowledge"
        >
          导入文档
        </button>
      </template>
      <div
        class="af-faint"
        style="margin-top: 6px"
      >
        「运行」按画布当前草稿生成版本快照执行，不会偷偷跑旧的已发布版本；「冻结并发布」才会影响正式版本。
      </div>
    </div>

    <div style="flex: 1; display: flex; min-height: 0; position: relative">
      <NodePalette
        v-if="canvasEditable"
        :start-taken="hasStart"
        :in-subgraph="inSubgraph"
        @add="addNode"
      />
      <div
        ref="paneRef"
        class="af-pane"
        style="flex: 1; position: relative; min-width: 0"
        @dblclick="onPaneDblClick"
        @dragover="onDragOver"
        @drop="onDropNode"
      >
        <VueFlow
          ref="flowRef"
          v-model:nodes="nodesForFlow"
          v-model:edges="edgesForFlow"
          class="af-flow"
          :delete-key-code="null"
          :selection-key-code="'Shift'"
          :multi-selection-key-code="'Control'"
          :connection-radius="26"
          :fit-view-on-init="true"
          :only-render-visible-elements="largeGraph"
          :nodes-draggable="canvasEditable"
          :nodes-connectable="canvasEditable"
          :edges-updatable="canvasEditable"
          @init="onFlowInit"
          @move="onFlowMove"
          @nodes-initialized="onNodesInitialized"
          @connect="onConnect"
          @edge-update="onEdgeUpdate"
          @node-click="onNodeClick"
          @edge-click="onEdgeClick"
          @pane-click="clearSelection"
          @node-drag-start="onNodeDragStart"
          @node-drag-stop="onNodeDragStop"
          @selection-end="syncSelectionFromFlow"
          @selection-drag-stop="syncSelectionFromFlow"
        >
          <Background
            :gap="24"
            pattern-color="var(--af-grid-line)"
          />
          <Controls />
          <template #node-af="props">
            <WorkflowNode
              v-bind="props"
              :issue-count="nodeIssueCount(props.id)"
              :issue-title="nodeIssueTitle(props.id)"
              :preview-block-reason="previewBlockReasonFor(props.id)"
              @update-config="(patch: Record<string, unknown>) => patchNodeConfig(props.id, patch)"
              @expand="openFullConfig(props.id)"
              @pick-model="openModelHub(props.id)"
              @preview="openPreview(props.id)"
            />
          </template>
        </VueFlow>
        <div
          v-if="issuesOpen"
          class="af-issue-panel"
          role="dialog"
          aria-label="校验问题列表"
        >
          <div class="af-issue-panel__head">
            <span>校验问题 · {{ issues.length }}</span>
            <div class="af-spacer" />
            <button
              class="af-btn af-btn--sm"
              title="关闭"
              @click="issuesOpen = false"
            >
              ×
            </button>
          </div>
          <p
            v-if="!issues.length"
            class="af-faint"
            style="margin: 8px 0; font-size: 12px"
          >
            当前没有校验问题
          </p>
          <ul
            v-else
            class="af-issue-panel__list"
          >
            <li
              v-for="(issue, i) in issues"
              :key="`${issue.nodeKey ?? 'flow'}-${issue.message}-${i}`"
            >
              <button
                type="button"
                class="af-issue-panel__item"
                title="定位到对应节点或连线"
                @click="locateIssue(issue)"
              >
                <span class="af-issue-panel__msg">{{ issue.message }}</span>
                <span class="mono af-faint">
                  {{ issue.edge ? `连线 ${issue.edge.from} → ${issue.edge.to}` : (issue.nodeKey ?? '工作流') }}
                </span>
              </button>
            </li>
          </ul>
        </div>
        <FlowMinimap
          v-if="showMinimap"
          :nodes="nodes"
          :viewport="viewport"
          :pane-width="paneSize.width"
          :pane-height="paneSize.height"
          :selected-ids="selectedKeys"
          @navigate="onMinimapNavigate"
        />
        <div
          v-if="selectedEdgeId || selectedKeys.length"
          class="af-selection"
        >
          <span class="mono af-dim">
            {{
              selectedEdgeId
                ? `连线 ${selectedEdgeLabel}`
                : selectedKeys.length > 1
                  ? `已选 ${selectedKeys.length} 个节点`
                  : `节点 ${selectedKey}`
            }}
          </span>
          <template v-if="selectedEdgeId && edgeBranchOptions.length">
            <span
              class="af-faint"
              :class="{ 'af-danger': selectedEdgeMissingBranch }"
            >branch（必填）</span>
            <input
              class="af-input mono af-selection__branch"
              list="af-edge-branches"
              :value="selectedEdgeBranch"
              placeholder="选择分支"
              :title="`必填：${edgeBranchOptions.join(' / ')}`"
              :disabled="!canvasEditable"
              @input="setSelectedEdgeBranch(($event.target as HTMLInputElement).value)"
            >
            <span
              v-if="selectedEdgeMissingBranch"
              class="af-danger"
              style="font-size: 11px"
            >缺少分支标签</span>
            <datalist id="af-edge-branches">
              <option
                v-for="b in edgeBranchOptions"
                :key="b"
                :value="b"
              />
            </datalist>
          </template>
          <button
            v-if="!selectedEdgeId && selectedKeys.length > 1"
            class="af-btn af-btn--sm"
            :title="canvasEditable ? 'Ctrl+C 复制，Ctrl+V 粘贴' : editDisabledTitle"
            :disabled="!canvasEditable"
            @click="copySelected"
          >
            复制所选
          </button>
          <button
            class="af-btn af-btn--sm af-btn--danger"
            :disabled="!canvasEditable"
            :title="!canvasEditable ? editDisabledTitle : undefined"
            @click="removeSelected"
          >
            删除
          </button>
          <span class="af-faint">Del</span>
        </div>
        <div
          v-if="pendingConnection"
          class="af-selection"
        >
          <span class="mono af-dim">连线 {{ pendingConnection.source }} → {{ pendingConnection.target }}</span>
          <span class="af-danger">选择分支（必填）</span>
          <button
            v-for="opt in pendingBranchChoices"
            :key="opt.branch"
            class="af-btn af-btn--sm"
            :disabled="opt.used || !canvasEditable"
            :title="opt.used ? '该分支已经有出边' : `使用分支 ${opt.branch}`"
            @click="choosePendingBranch(opt.branch)"
          >
            {{ opt.branch }}
          </button>
          <span
            v-if="!pendingBranchChoices.length"
            class="af-faint"
          >先在节点配置里添加分支</span>
          <button
            class="af-btn af-btn--sm"
            @click="cancelPendingConnect"
          >
            取消
          </button>
        </div>
        <DslSourcePanel
          v-if="sourceMode"
          :dsl="dslForSource"
          @apply="applySourceDsl"
          @close="sourceMode = false"
        />
        <NodeSearch
          v-if="searchOpen && canvasEditable"
          :in-subgraph="inSubgraph"
          :has-start="hasStart"
          :anchor-id="selectedKey"
          @add="addFromSearch"
          @close="searchOpen = false"
        />
      </div>
      <ConfigDrawer
        v-if="canvasEditable"
        :node="selectedNode"
        :issues="issues"
        :model-catalog="modelCatalog"
        :llm-connections="llmConnections"
        :knowledge-bases="knowledgeBases"
        :variables="variables"
        :upstream-nodes="upstreamNodes"
        :connectors="connectors"
        :workflow-options="workflowOptions"
        :preview-block-reason="selectedPreviewBlockReason"
        @update="updateNode"
        @close="clearSelection"
        @remove="removeNode"
        @edit-subgraph="enterSubgraph"
        @pick-model="selectedNode && openModelHub(selectedNode.key)"
        @probe-models="probeConnectionModels"
        @open-knowledge="goKnowledge"
        @preview="selectedNode && openPreview(selectedNode.key)"
      />
    </div>

    <div
      v-show="!narrow"
      :style="!canvasEditable ? 'pointer-events: none; opacity: 0.6' : undefined"
    >
      <VariablesPanel
        :variables="variables"
        @update="updateVariables"
      />
    </div>

    <ModelHub
      v-if="canEdit && modelHubFor"
      :current-model="currentModelLabel(modelHubFor)"
      @connected="onModelConnected"
      @builtin="useBuiltinModel"
      @manage="goConnectors"
      @close="closeModelHub"
    />

    <div
      v-if="runDialog"
      class="af-modal-backdrop"
      @click.self="runDialog = false"
    >
      <div class="af-panel af-modal">
        <div
          class="af-page-title"
          style="margin-bottom: 8px"
        >
          运行工作流
        </div>
        <div
          v-if="legacyState?.blocked"
          class="af-error-box"
          style="margin-bottom: 10px; line-height: 1.6; font-size: 12px"
        >
          <strong>这条流程跑不起来</strong> · {{ legacyState.summary }}
        </div>
        <div
          v-if="issues.length"
          class="af-error-box"
          style="margin-bottom: 10px; line-height: 1.6; font-size: 12px"
          role="alert"
        >
          <strong>还有 {{ issues.length }} 处校验问题，修复后才能运行</strong>
          <ul class="af-issue-list">
            <li
              v-for="(issue, i) in issues"
              :key="`run-issue-${i}`"
            >
              <button
                type="button"
                class="af-link-btn"
                title="关闭弹窗并定位到该问题"
                @click="runDialog = false; locateIssue(issue)"
              >
                {{ issue.message }}
              </button>
            </li>
          </ul>
        </div>
        <label class="af-label">initialVariables</label>
        <p
          class="af-faint"
          style="margin: 0 0 8px; font-size: 12px"
        >
          必填：{{ requiredVariableNames }}；其余为流程内部变量，保持默认即可。
        </p>
        <p
          class="af-faint"
          style="margin: 0 0 8px; font-size: 11px"
        >
          本次执行用画布当前草稿的版本快照，不改变已发布版本；同内容草稿不会重复冻结。
        </p>
        <RunVariablesForm
          v-model="runVariables"
          :variables="variables"
        />
        <p
          v-if="runMissing.length"
          class="af-danger"
          style="margin: 8px 0 0; font-size: 12px"
        >
          还差必填项：{{ runMissing.join('、') }}
        </p>
        <div style="display: flex; gap: 8px; margin-top: 12px; justify-content: flex-end">
          <button
            class="af-btn af-btn--sm"
            @click="runDialog = false"
          >
            取消
          </button>
          <button
            class="af-btn af-btn--sm af-btn--primary"
            :disabled="busy || runMissing.length > 0 || issues.length > 0"
            @click="run"
          >
            触发执行
          </button>
        </div>
      </div>
    </div>

    <WorkflowDefaultsDialog
      v-if="canEdit && defaultsOpen"
      :current="defaults.llm"
      :catalog="modelCatalog"
      :connections="llmConnections"
      :llm-node-count="llmNodeCount"
      @save="saveDefaults"
      @close="defaultsOpen = false"
    />

    <NodePreviewPanel
      v-if="canEdit && previewNode"
      :workflow-id="workflowId"
      :node-key="previewNode.key"
      :node-type="previewNode.type"
      :dsl="toDsl()"
      :variables="variables"
      @close="previewKey = null"
    />

    <div
      v-if="onboardOpen"
      class="af-modal-backdrop"
      @click.self="finishOnboarding()"
    >
      <div
        class="af-panel af-modal af-onboarding"
        role="dialog"
        aria-label="新手引导"
      >
        <div class="af-onboard__steps">
          <span
            v-for="n in 3"
            :key="n"
            class="af-onboard__dot"
            :class="{ 'af-onboard__dot--active': onboardStep === n - 1 }"
          />
          <span class="af-faint mono">第 {{ onboardStep + 1 }} / 3 步</span>
        </div>
        <template v-if="onboardStep === 0">
          <div class="af-page-title">
            1 · 添加节点
          </div>
          <p class="af-onboard__text">
            从左侧节点面板<strong>点击添加</strong>，或直接把节点<strong>拖到画布上的指定位置</strong>。
            也可以双击画布空白处或按空格搜索节点。
          </p>
        </template>
        <template v-else-if="onboardStep === 1">
          <div class="af-page-title">
            2 · 连接与配置
          </div>
          <p class="af-onboard__text">
            从节点右侧端口拖到下一个节点即可连线；拖动连线端点可以改接到别的节点。
            选中节点或连线后，在右侧配置面板填写参数，提示词里可以用「插入引用」选择变量和上游节点输出。
          </p>
        </template>
        <template v-else>
          <div class="af-page-title">
            3 · 运行与调试
          </div>
          <p class="af-onboard__text">
            点「运行」按当前草稿执行；配置有误时点顶部的校验问题列表可直接定位。
            想先看单个节点的结果可以「试跑」。不熟悉结构时，可以从可直接运行的示例模板开始：
          </p>
        </template>
        <div class="af-onboard__actions">
          <button
            v-if="onboardStep > 0"
            class="af-btn af-btn--sm"
            @click="onboardStep -= 1"
          >
            上一步
          </button>
          <button
            class="af-btn af-btn--sm"
            @click="finishOnboarding()"
          >
            跳过
          </button>
          <div class="af-spacer" />
          <template v-if="onboardStep < 2">
            <button
              class="af-btn af-btn--sm af-btn--primary"
              @click="onboardStep += 1"
            >
              下一步
            </button>
          </template>
          <template v-else>
            <button
              class="af-btn af-btn--sm"
              @click="finishOnboarding(true)"
            >
              打开示例模板
            </button>
            <button
              class="af-btn af-btn--sm af-btn--primary"
              @click="finishOnboarding()"
            >
              开始搭建
            </button>
          </template>
        </div>
      </div>
    </div>

    <div
      v-if="templateOpen"
      class="af-modal-backdrop"
      @click.self="closeTemplates"
    >
      <div class="af-panel af-modal">
        <div
          class="af-page-title"
          style="margin-bottom: 8px"
        >
          {{ pendingTemplate ? '确认替换草稿' : '从模板新建' }}
        </div>
        <template v-if="!pendingTemplate">
          <p
            class="af-faint"
            style="margin: 0 0 12px; font-size: 12px; line-height: 1.6"
          >
            模板只替换当前草稿，已发布版本不受影响。模型默认走进程级 OpenAI 兼容端点，
            也可在「连接器」页建连接后由画布一键切换。
          </p>
          <button
            v-for="t in WORKFLOW_TEMPLATES"
            :key="t.id"
            class="af-btn af-btn--sm"
            style="display: block; width: 100%; text-align: left; margin-bottom: 8px"
            @click="pendingTemplate = t"
          >
            <span style="font-weight: 500">{{ t.name }}</span>
            <span
              class="af-faint"
              style="margin-left: 8px; font-size: 11px"
            >{{ t.description }}</span>
          </button>
        </template>
        <template v-else>
          <p
            class="af-faint"
            style="margin: 0; font-size: 12px; line-height: 1.6"
          >
            将用「{{ pendingTemplate?.name }}」替换当前草稿，包含
            {{ pendingTemplate?.dsl.nodes.length ?? 0 }} 个节点、
            {{ pendingTemplate?.dsl.edges.length ?? 0 }} 条连线。
          </p>
          <div style="display: flex; gap: 8px; justify-content: flex-end; margin-top: 12px">
            <button
              class="af-btn af-btn--sm"
              @click="pendingTemplate = null"
            >
              返回
            </button>
            <button
              class="af-btn af-btn--sm af-btn--primary"
              @click="confirmTemplate"
            >
              确认替换
            </button>
          </div>
        </template>
        <div style="margin-top: 12px">
          <button
            class="af-btn af-btn--sm"
            @click="closeTemplates"
          >
            取消
          </button>
        </div>
      </div>
    </div>
  </div>
</template>

<style>
.af-breadcrumb {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 12px;
  background: var(--af-panel);
  border-bottom: 1px solid var(--af-border);
  flex: none;
}

.af-flow {
  background: var(--af-bg);
}

.af-conflict {
  margin: 8px 12px 0;
  padding: 10px 12px;
  border-color: var(--af-danger);
}

/* 装配管线：青色实线，默认通电流动；这是工程蓝图的核心签名动作 */
.af-flow .vue-flow__edge-path {
  stroke: var(--af-accent);
  stroke-width: 1.6;
  stroke-dasharray: 6 5;
  animation: af-pipe-flow 1.2s linear infinite;
}

@keyframes af-pipe-flow {
  to { stroke-dashoffset: -22; }
}

.af-flow .vue-flow__edge:hover .vue-flow__edge-path {
  stroke: var(--af-run);
  stroke-width: 2;
}

.af-flow .vue-flow__edge.selected .vue-flow__edge-path,
.af-flow .vue-flow__edge.selected:hover .vue-flow__edge-path {
  stroke: var(--af-primary);
  stroke-width: 2.6;
  stroke-dasharray: none;
  animation: none;
  filter: drop-shadow(0 0 3px var(--af-primary-glow));
}

@media (prefers-reduced-motion: reduce) {
  .af-flow .vue-flow__edge-path { animation: none; stroke-dasharray: none; }
}

/* 分支节点缺少分支标签的历史连线：红色虚线，选中条同时给出文字错误 */
.af-flow .vue-flow__edge.af-edge--invalid .vue-flow__edge-path,
.af-flow .vue-flow__edge.af-edge--invalid:hover .vue-flow__edge-path {
  stroke: var(--af-danger);
  stroke-width: 2.5;
  stroke-dasharray: 6 4;
}

.af-selection {
  position: absolute;
  left: 50%;
  bottom: 14px;
  transform: translateX(-50%);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 10px;
  background: var(--af-panel);
  border: 1px solid var(--af-border-strong);
  border-radius: var(--af-radius);
  font-size: 12px;
  z-index: 5;
}

.af-selection__branch {
  width: 120px;
  padding: 2px 6px;
  font-size: 11.5px;
}

.af-flow .vue-flow__controls {
  background: var(--af-panel);
  border: 1px solid var(--af-border);
}

.af-flow .vue-flow__controls-button {
  background: var(--af-panel);
  border-bottom: 1px solid var(--af-border);
  fill: var(--af-text-dim);
}

.af-modal-backdrop {
  position: fixed;
  inset: 0;
  background: var(--af-backdrop);
  display: grid;
  place-items: center;
  z-index: 20;
}

.af-modal {
  width: 480px;
  padding: 18px;
}

.af-field-errors {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.6;
}

.af-field-errors__field {
  margin-right: 6px;
  color: var(--af-danger);
}

.af-issue-list {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.6;
}

.af-link-btn {
  padding: 0;
  border: none;
  background: none;
  color: var(--af-accent);
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.af-link-btn:hover {
  text-decoration: underline;
}

.af-issue-panel {
  position: absolute;
  top: 10px;
  left: 12px;
  z-index: 8;
  width: 360px;
  max-width: calc(100% - 24px);
  max-height: 46%;
  display: flex;
  flex-direction: column;
  background: var(--af-panel);
  border: 1px solid var(--af-border-strong);
  border-radius: var(--af-radius);
  box-shadow: var(--af-shadow);
}

.af-issue-panel__head {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-bottom: 1px solid var(--af-border);
  font-size: 12px;
  font-weight: 600;
}

.af-issue-panel__list {
  list-style: none;
  margin: 0;
  padding: 4px;
  overflow: auto;
}

.af-issue-panel__item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  width: 100%;
  padding: 6px 8px;
  background: transparent;
  border: none;
  border-radius: var(--af-radius-sm);
  color: var(--af-text);
  text-align: left;
  cursor: pointer;
  font-size: 12px;
  line-height: 1.5;
}

.af-issue-panel__item:hover {
  background: var(--af-raised);
}

.af-issue-panel__msg {
  color: var(--af-danger);
}

.af-onboarding {
  width: 520px;
}

.af-onboard__steps {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 12px;
}

.af-onboard__dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--af-border-strong);
}

.af-onboard__dot--active {
  background: var(--af-accent);
}

.af-onboard__text {
  margin: 8px 0 0;
  font-size: 13px;
  line-height: 1.8;
  color: var(--af-text-dim);
}

.af-onboard__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 16px;
}

/* 顶栏操作很多：保持单行、子项不收缩、文字不换行；1440/1600 等较窄桌面宽度下
   改为横向滚动，避免 flex 把中文按钮挤成竖排。≤900px 的窄屏模式仍换行排列。 */
.af-canvas-topbar {
  flex-wrap: nowrap;
  overflow-x: auto;
  overflow-y: hidden;
  white-space: nowrap;
  scrollbar-width: thin;
  scrollbar-color: var(--af-border-strong) transparent;
}

.af-canvas-topbar > :not(.af-spacer) {
  flex-shrink: 0;
}

.af-canvas-topbar .af-spacer {
  flex: 1 1 0;
  min-width: 0;
}

.af-canvas-topbar .af-btn,
.af-canvas-topbar button,
.af-canvas-topbar a {
  flex-shrink: 0;
  white-space: nowrap;
}

@media (max-width: 900px) {
  .af-canvas-topbar {
    height: auto;
    min-height: 56px;
    flex-wrap: wrap;
    gap: 8px;
    padding: 8px 12px;
    overflow-x: visible;
    white-space: normal;
  }

  .af-selection {
    max-width: calc(100% - 24px);
    flex-wrap: wrap;
  }
}
</style>

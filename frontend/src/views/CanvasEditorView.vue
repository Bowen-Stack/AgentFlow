<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { VueFlow } from '@vue-flow/core'
import type { Connection, Edge as FlowEdge, Node as FlowNode } from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import { workflowApi, executionApi, llmApi, connectorApi, knowledgeApi } from '@/api'
import { ApiError } from '@/api/http'
import { describeError, errorText } from '@/api/errors'
import { bindConnectionToLlmNodes, inspectLegacyDsl } from '@/dsl/legacy-dsl'
import { flowToDsl, dslToFlow, newNodeConfig, AF_NODE_TYPE } from '@/dsl/flow-convert'
import { addEdge, removeEdge as removeEdgeOp, removeNode as removeNodeOp, markSelectedEdge, setEdgeBranch } from '@/dsl/graph-ops'
import type { CanvasEdge } from '@/dsl/graph-ops'
import type { FlowNodeLike } from '@/dsl/flow-convert'
import { MAX_SUBGRAPH_DEPTH, validateDslLocal } from '@/dsl/validate'
import type { ValidationIssue } from '@/dsl/validate'
import { initialVariables } from '@/dsl/run-defaults'
import { missingRequired } from '@/dsl/run-input'
import { connectionProblem, edgeMissingBranch, nodeRequiresBranch } from '@/dsl/connection'
import { autoLayout } from '@/dsl/auto-layout'
import NodeSearch from '@/components/canvas/NodeSearch.vue'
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
const selectedKey = ref<string | null>(null)
const selectedEdgeId = ref<string | null>(null)
/** 从分支节点拉出的连线：先选分支，选完才真正落到画布上（不再产生无标签出边）。 */
const pendingConnection = ref<{ source: string; target: string } | null>(null)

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
/** 双击画布 / 空格唤起的节点搜索，以及单节点复制粘贴。 */
const searchOpen = ref(false)
const clipboardNode = ref<FlowNodeLike | null>(null)
const templateOpen = ref(false)
const pendingTemplate = ref<WorkflowTemplate | null>(null)
/** 从节点卡片 / 配置抽屉唤起的模型接入向导；值为目标节点 id。 */
const modelHubFor = ref<string | null>(null)
/** 本空间的知识库，供 retrieval 节点选择文档集。 */
const knowledgeBases = ref<{ id: string; name: string; documentCount: number }[]>([])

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
function fitViewSoon(): void {
  void nextTick(() => {
    requestAnimationFrame(() => {
      void flowRef.value?.fitView?.({ padding: 0.15 })
    })
  })
}

const dslForSource = computed<WorkflowDsl>(() => toDsl())

const selectedNode = computed<DslNode | null>(() => {
  const n = nodes.value.find((x) => x.id === selectedKey.value)
  if (!n) return null
  return {
    key: n.id,
    type: n.data.nodeType,
    name: n.data.label === n.id ? undefined : n.data.label,
    timeoutMs: (n.data.config as Record<string, unknown>).timeoutMs as number | undefined,
    config: n.data.config ?? {},
  }
})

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
  const used = new Set(
    edges.value
      .filter((e) => e.source === source.id && typeof e.label === 'string' && e.label)
      .map((e) => e.label as string),
  )
  return branchOptions({
    type: source.data.nodeType,
    config: (source.data.config ?? {}) as Record<string, unknown>,
  }).map((branch) => ({ branch, used: used.has(branch) }))
})

function beginBranchConnect(source: string, target: string): boolean {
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
  pendingConnection.value = { source, target }
  selectedKey.value = null
  selectedEdgeId.value = null
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
  return true
}

function choosePendingBranch(branch: string): void {
  const pending = pendingConnection.value
  if (!pending) return
  const used = edges.value.some((e) => e.source === pending.source && e.label === branch)
  if (used) {
    notice.value = `分支「${branch}」已经有出边，请先删除或改掉原有连线`
    return
  }
  const next = addEdge(edges.value, pending.source, pending.target, branch)
  if (!next) {
    notice.value = `连线 ${pending.source} → ${pending.target}（${branch}）已存在`
    return
  }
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
    return
  }
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  lastSavedJson = JSON.stringify(toDsl())
  dirty.value = false
  saveState.value = 'saved'
}

/** DSL 源码面板点击「应用」：立即视为未保存并触发保存，避免停留在伪「已保存」状态。 */
function applySourceDsl(dsl: WorkflowDsl): void {
  if (!canEdit.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能编辑工作流'
    return
  }
  applyDsl(dsl, { dirty: true })
  void saveNow(true)
}

/** 从 rootDsl 重新装载当前层；路径失效（例如 JSON 里删掉了 body）时退回根层。 */
function loadLayer(): void {
  const base = rootDsl.value
  if (!base) return
  const graph = path.value.length
    ? readSubgraphPath(base, path.value)
    : { nodes: base.nodes, edges: base.edges }
  if (!graph) {
    path.value = []
    notice.value = '子图已不存在，已回到工作流根层'
    loadLayer()
    return
  }
  const flow = dslToFlow({ ...base, nodes: graph.nodes, edges: graph.edges })
  nodes.value = flow.nodes
  edges.value = flow.edges
  variables.value = base.variables ?? {}
  defaults.value = base.defaults ?? {}
  selectedKey.value = null
  selectedEdgeId.value = null
  pendingConnection.value = null
  issues.value = validateDslLocal(toDsl())
  fitViewSoon()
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

function addNode(type: NodeType): void {
  if (!canEdit.value) {
    notice.value = '当前账号没有此操作权限：只读成员不能编辑工作流'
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
  const llmDefault = type === 'llm' ? newLlmDefaults() : null
  const config = newNodeConfig(
    type,
    llmDefault?.model ?? (type === 'llm' ? modelCatalog.value.defaultModel : undefined),
    llmDefault?.connection ?? null,
    type === 'retrieval' ? knowledgeBases.value[0]?.id : undefined,
  )
  // 工作流默认模型优先于连接自带的默认模型：连接只提供端点，模型按默认值来
  if (llmDefault?.model) {
    config.model = llmDefault.model
    config.connectionId = llmDefault.connection?.id
  }
  nodes.value = [
    ...nodes.value,
    {
      id: key,
      type: AF_NODE_TYPE,
      position: { x: 220 + offset, y: 140 + offset },
      data: {
        nodeType: type,
        label: key,
        config,
      },
    },
  ]
  selectedKey.value = key
  selectedEdgeId.value = null
}

function onConnect(conn: Connection): void {
  if (!canEdit.value) {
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
  const next = addEdge(edges.value, conn.source, conn.target)
  if (!next) {
    notice.value = `连线 ${conn.source} → ${conn.target} 已存在`
    return
  }
  edges.value = next
}

/** 只有一条选中通道：选中节点或选中连线，二者互斥。 */
function selectNode(id: string): void {
  pendingConnection.value = null
  selectedKey.value = id
  selectedEdgeId.value = null
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
}

function selectEdge(id: string): void {
  pendingConnection.value = null
  selectedEdgeId.value = id
  selectedKey.value = null
  edges.value = markSelectedEdge(edges.value, id)
}

function clearSelection(): void {
  pendingConnection.value = null
  selectedKey.value = null
  selectedEdgeId.value = null
  if (edges.value.some((e) => e.selected)) {
    edges.value = markSelectedEdge(edges.value, null)
  }
}

function onNodeClick(e: unknown): void {
  const id = (e as { node?: { id?: string } }).node?.id
  if (id) selectNode(id)
}

function onEdgeClick(e: unknown): void {
  const id = (e as { edge?: { id?: string } }).edge?.id
  if (id) selectEdge(id)
}

function updateNode(updated: DslNode): void {
  if (!canEdit.value) return
  nodes.value = nodes.value.map((n) =>
    n.id === updated.key
      ? {
          ...n,
          data: {
            ...n.data,
            label: updated.name ?? updated.key,
            config: updated.config,
          },
        }
      : n,
  )
}

/** 节点卡片内联编辑：只改顶层字段，不重建节点，也不触碰嵌套结构。 */
function patchNodeConfig(id: string, patch: Record<string, unknown>): void {
  if (!canEdit.value) return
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
      const next = addEdge(edges.value, anchor, created)
      if (next) edges.value = next
    }
  }
  searchOpen.value = false
}

function tidyLayout(): void {
  if (!canEdit.value) return
  nodes.value = autoLayout(nodes.value, edges.value)
  fitViewSoon()
  notice.value = '已按依赖层级整理布局'
}

function copySelected(): void {
  const node = nodes.value.find((n) => n.id === selectedKey.value)
  if (!node) {
    notice.value = '先选中一个节点再复制'
    return
  }
  clipboardNode.value = JSON.parse(JSON.stringify(node)) as FlowNodeLike
  notice.value = `已复制节点 ${node.id}`
}

function pasteNode(): void {
  if (!canEdit.value) return
  const source = clipboardNode.value
  if (!source) {
    notice.value = '剪贴板里没有节点'
    return
  }
  if (source.data.nodeType === 'start') {
    notice.value = 'start 节点只能有一个，不能粘贴'
    return
  }
  let key = `${source.data.nodeType}_${++keyCounter}`
  while (nodes.value.some((n) => n.id === key)) key = `${source.data.nodeType}_${++keyCounter}`
  nodes.value = [
    ...nodes.value,
    {
      ...(JSON.parse(JSON.stringify(source)) as FlowNodeLike),
      id: key,
      position: { x: source.position.x + 48, y: source.position.y + 48 },
      data: {
        ...(JSON.parse(JSON.stringify(source.data)) as FlowNodeLike['data']),
        label: key,
      },
    },
  ]
  selectNode(key)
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
  if (!canEdit.value) return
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
  const next = removeNodeOp(nodes.value, edges.value, key)
  nodes.value = next.nodes
  edges.value = next.edges
  if (selectedKey.value === key) selectedKey.value = null
  if (selectedEdgeId.value && !edges.value.some((e) => e.id === selectedEdgeId.value)) {
    selectedEdgeId.value = null
  }
}

function removeEdge(id: string): void {
  if (!canEdit.value) return
  edges.value = removeEdgeOp(edges.value, id)
  if (selectedEdgeId.value === id) selectedEdgeId.value = null
}

/** 选中条上的删除入口：连线优先于节点（两者互斥，此处只做兜底）。 */
function removeSelected(): void {
  if (selectedEdgeId.value) removeEdge(selectedEdgeId.value)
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
        issues.value = e.fieldErrors.map((f) => ({ nodeKey: f.field, message: f.message }))
      }
      const described = describeError(e)
      error.value = described.detail
        ? `${described.text}：${described.detail}`
        : (described.hint ? `${described.text}，${described.hint}` : described.text)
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
    issues.value = validateDslLocal(toDsl())
if (draftConflict.value) return
    if (dslSnapshot() === lastSavedJson) {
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
  if (!canEdit.value) {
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
  const mod = e.ctrlKey || e.metaKey
  if (mod && e.key === 's') {
    e.preventDefault()
    void saveNow(true)
  } else if (mod && e.key.toLowerCase() === 'c' && !isTextEntry(e.target)) {
    e.preventDefault()
    copySelected()
  } else if (mod && e.key.toLowerCase() === 'v' && !isTextEntry(e.target)) {
    e.preventDefault()
    pasteNode()
  } else if (e.key === ' ' && !isTextEntry(e.target) && !runDialog.value) {
    e.preventDefault()
    searchOpen.value = true
  } else if (e.key === 'Escape') {
    if (pendingConnection.value) cancelPendingConnect()
    clearSelection()
    sourceMode.value = false
  } else if (e.key === 'Delete' || e.key === 'Backspace') {
    if (isTextEntry(e.target)) return
    if (selectedEdgeId.value) {
      e.preventDefault()
      removeEdge(selectedEdgeId.value)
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
  runVariables.value = initialVariables(variables.value)
  runDialog.value = true
}

/** 试跑面板：把卡片 / 抽屉上的入口收敛到同一个状态，面板关闭即清空。 */
function openPreview(key: string): void {
  if (!canEdit.value) return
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

onMounted(async () => {
  void loadModelCatalog()
  void loadLlmConnections()
  void loadKnowledgeBases()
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
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('beforeunload', onBeforeUnload)
  removeRouteGuard?.()
  removeRouteGuard = null
  if (saveTimer) {
    clearTimeout(saveTimer)
    saveTimer = null
  }
  // 离开页面前尽量再落一次盘；失败时组件已卸载，无法再提示
  if (dirty.value) void saveNow()
})
</script>

<template>
  <div style="display: flex; flex-direction: column; height: 100%">
    <div
      class="af-topbar"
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
      <span
        v-if="issues.length"
        class="af-danger mono"
        style="font-size: 11px"
      >
        {{ issues.length }} 处校验问题
      </span>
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
        title="从常用流程骨架开始"
        :disabled="!canEdit"
        @click="openTemplates"
      >
        模板
      </button>
      <button
        class="af-btn af-btn--sm"
        title="新建 llm 节点继承的模型"
        :disabled="!canEdit"
        @click="defaultsOpen = true"
      >
        默认模型
      </button>
      <button
        class="af-btn af-btn--sm"
        title="双击画布或按空格唤起"
        :disabled="!canEdit"
        @click="searchOpen = true"
      >
        搜索节点
      </button>
      <button
        class="af-btn af-btn--sm"
        title="按依赖层级自动排布"
        :disabled="!canEdit"
        @click="tidyLayout"
      >
        整理布局
      </button>
      <button
        class="af-btn af-btn--sm"
        title="Ctrl+C 复制选中节点"
        :disabled="!canEdit"
        @click="copySelected"
      >
        复制
      </button>
      <button
        class="af-btn af-btn--sm"
        title="Ctrl+V 粘贴"
        :disabled="!canEdit"
        @click="pasteNode"
      >
        粘贴
      </button>
      <button
        class="af-btn af-btn--sm"
        :disabled="!canEdit"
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
      <span
        v-if="canEdit && !canPublish"
        class="af-faint"
        style="font-size: 11px"
        title="发布类操作需要空间管理员角色"
      >发布需管理员</span>
      <button
        class="af-btn af-btn--sm"
        :disabled="busy || !canEdit"
        :title="!canEdit ? '只读成员不能冻结版本' : undefined"
        @click="freeze"
      >
        冻结版本
      </button>
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="busy || !canEdit || !canPublish"
        :title="!canEdit ? '只读成员不能发布' : !canPublish ? '仅空间管理员可发布' : undefined"
        @click="freezeAndPublish"
      >
        冻结并发布
      </button>
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="busy || !canEdit"
        :title="!canEdit ? '只读成员不能运行工作流' : undefined"
        @click="openRunDialog"
      >
        运行
      </button>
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
      {{ error }}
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
        v-if="canEdit"
        :start-taken="hasStart"
        :in-subgraph="inSubgraph"
        @add="addNode"
      />
      <div
        style="flex: 1; position: relative"
        @dblclick="onPaneDblClick"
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
          :nodes-draggable="canEdit"
          :nodes-connectable="canEdit"
          :edges-updatable="canEdit"
          @nodes-initialized="fitViewSoon"
          @connect="onConnect"
          @node-click="onNodeClick"
          @edge-click="onEdgeClick"
          @pane-click="clearSelection"
        >
          <Background
            :gap="24"
            pattern-color="var(--af-grid-line)"
          />
          <Controls />
          <template #node-af="props">
            <WorkflowNode
              v-bind="props"
              @update-config="(patch: Record<string, unknown>) => patchNodeConfig(props.id, patch)"
              @expand="openFullConfig(props.id)"
              @pick-model="openModelHub(props.id)"
              @preview="openPreview(props.id)"
            />
          </template>
        </VueFlow>
        <div
          v-if="selectedEdgeId || selectedKey"
          class="af-selection"
        >
          <span class="mono af-dim">{{ selectedEdgeId ? `连线 ${selectedEdgeLabel}` : `节点 ${selectedKey}` }}</span>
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
              :disabled="!canEdit"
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
            class="af-btn af-btn--sm af-btn--danger"
            :disabled="!canEdit"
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
            :disabled="opt.used || !canEdit"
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
          v-if="searchOpen"
          :in-subgraph="inSubgraph"
          :has-start="hasStart"
          :anchor-id="selectedKey"
          @add="addFromSearch"
          @close="searchOpen = false"
        />
      </div>
      <ConfigDrawer
        v-if="canEdit"
        :node="selectedNode"
        :issues="issues"
        :model-catalog="modelCatalog"
        :llm-connections="llmConnections"
        :knowledge-bases="knowledgeBases"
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

    <div :style="!canEdit ? 'pointer-events: none; opacity: 0.6' : undefined">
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
            :disabled="busy || runMissing.length > 0"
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

.af-flow .vue-flow__edge-path {
  stroke: var(--af-neutral);
  stroke-width: 1.5;
}

.af-flow .vue-flow__edge:hover .vue-flow__edge-path {
  stroke: var(--af-accent);
}

.af-flow .vue-flow__edge.selected .vue-flow__edge-path,
.af-flow .vue-flow__edge.selected:hover .vue-flow__edge-path {
  stroke: var(--af-accent);
  stroke-width: 2.5;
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
</style>

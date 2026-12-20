<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { connectorApi, workflowApi } from '@/api'
import { approverExpressionError } from '@/dsl/approver-expr'
import { mergeFacts } from '@/dsl/model-capabilities'
import {
  APPROVER_ROLES,
  APPROVER_TYPE_LABELS,
  APPROVER_TYPES,
  LLM_PROVIDERS,
  LLM_PROVIDER_LABELS,
  PARALLEL_JOIN_LABELS,
  PARALLEL_JOIN_POLICIES,
  SUBWORKFLOW_VERSION_POLICIES,
  SUBWORKFLOW_VERSION_POLICY_LABELS,
  TIMEOUT_ACTIONS,
  TIMEOUT_ACTION_LABELS,
} from '@/dsl/contract-enums'
import { defaultParallelBranch } from '@/dsl/flow-convert'
import { probeErrorMessage } from '@/dsl/model-connection'
import { NODE_HELP, NODE_TYPE_LABELS } from '@/dsl/node-card'
import { previewBlockReason as computePreviewBlockReason } from '@/dsl/preview'
import { scanNodeSecrets } from '@/dsl/secret-scan'
import type { SubgraphRef } from '@/dsl/subgraph'
import type { DslNode, VariableSpec } from '@/dsl/types'
import type {
  ConnectorDto,
  McpPromptItem,
  McpResourceItem,
  McpToolItem,
  ModelFactsDto,
  ProbeModelItem,
} from '@/types/api'
import ModelFactsChips from './ModelFactsChips.vue'
import RefPicker from './RefPicker.vue'

defineOptions({ name: 'ConfigDrawer' })

const props = withDefaults(
  defineProps<{
    node: DslNode | null
    issues: { nodeKey?: string; field?: string; message: string }[]
    /** 模型清单的加载态；loaded=false 表示画布仍在拉取。 */
    modelCatalog?: {
      loaded: boolean
      configured: boolean
      error: string | null
      models: string[]
      items?: ModelFactsDto[]
    } | null
    /** 已启用且属于本空间的模型连接；选中后模型从该连接的清单里挑。 */
    llmConnections?: {
      id: string
      name: string
      models: string[]
      modelItems?: ProbeModelItem[]
      defaultModel: string
    }[]
    /** 本空间的知识库，供 retrieval 节点勾选文档集。 */
    knowledgeBases?: { id: string; name: string; documentCount: number }[]
    /** 工作流变量，供引用选择器列出 vars.*。 */
    variables?: Record<string, VariableSpec>
    /** 当前节点的上游节点（可引用 nodes.*.output）。 */
    upstreamNodes?: { key: string; type: string; label?: string }[]
    /** 当前空间全部启用的连接器。 */
    connectors?: ConnectorDto[]
    /** 可被 subworkflow 调用的工作流列表。 */
    workflowOptions?: { id: string; name: string }[]
    /** 画布计算好的试跑禁用原因；可试跑时为空串 / null。 */
    previewBlockReason?: string | null
  }>(),
  {
    modelCatalog: null,
    llmConnections: () => [],
    knowledgeBases: () => [],
    variables: () => ({}),
    upstreamNodes: () => [],
    connectors: () => [],
    workflowOptions: () => [],
    previewBlockReason: undefined,
  },
)

const emit = defineEmits<{
  update: [node: DslNode]
  close: []
  remove: [key: string]
  'edit-subgraph': [ref: SubgraphRef]
  'pick-model': []
  'probe-models': [id: string]
  'open-knowledge': []
  preview: []
}>()

/** 不支持的节点禁用试跑入口并说明原因（由画布按上游结构补充）。 */
const previewBlocked = computed<string | null>(() => {
  if (props.previewBlockReason !== undefined && props.previewBlockReason !== null) {
    return props.previewBlockReason || null
  }
  return props.node ? computePreviewBlockReason({ nodeType: props.node.type }) : null
})

const nodeHelp = computed(() =>
  props.node ? (NODE_HELP[props.node.type] ?? '') : '',
)

/** 提示词里出现疑似密钥时给出提醒；系统提示词不是保密位置。 */
const secretFindings = computed(() => {
  const cfg = (props.node?.config ?? {}) as Record<string, unknown>
  return props.node ? scanNodeSecrets(cfg) : []
})

/**
 * 只显示与当前节点相关的问题。
 * 子图内的问题 key 形如 `loop_1.body#body_end` / `loop_1#body`，
 * 用「key 前缀」匹配，让 loop / parallel 节点也能看到自己子图里的错。
 */
const nodeIssues = computed(() => {
  if (!props.node) return []
  const key = props.node.key
  return props.issues.filter((i) => {
    const k = i.nodeKey ?? ''
    return k === key || k.startsWith(`${key}.`) || k.startsWith(`${key}#`)
  })
})

function cfg<T>(key: string, fallback: T): T {
  const c = props.node?.config as Record<string, unknown> | undefined
  return (c?.[key] as T | undefined) ?? fallback
}

/** provider 侧会把 mock-* 占位名回落到服务端默认模型，界面上要说清"实际会下发什么"。 */
const modelWillFallback = computed(() => {
  if (!props.node) return false
  const c = props.node.config as Record<string, unknown>
  if (c.provider !== 'openai-compatible') return false
  const model = String(c.model ?? '')
  return !model || model.toLowerCase().startsWith('mock')
})

const connectionId = computed(() => cfg<string>('connectionId', ''))

/** 当前选中的模型连接；为空表示走进程级 AF_LLM_*。 */
const activeConnection = computed(
  () => props.llmConnections?.find((c) => c.id === connectionId.value) ?? null,
)

/**
 * 切换模型来源。切到某个连接时把 model 对齐到该连接的模型：留着上一个来源的模型名
 * 会被上游判 400，而节点配置又看不出这层关系。
 */
function setSource(id: string): void {
  if (!props.node) return
  if (!id) {
    emit('update', {
      ...props.node,
      config: { ...props.node.config, connectionId: undefined },
    })
    return
  }
  const target = props.llmConnections?.find((c) => c.id === id)
  const current = cfg<string>('model', '')
  const model =
    target && target.models.length && !target.models.includes(current)
      ? target.defaultModel || target.models[0]
      : current
  emit('update', {
    ...props.node,
    config: { ...props.node.config, connectionId: id, model },
  })
}

const modelOptions = computed(() => props.modelCatalog?.models ?? [])

const capabilityItems = computed<ModelFactsDto[]>(() =>
  mergeFacts(activeConnection.value?.modelItems, props.modelCatalog?.items),
)

/** retrieval 节点勾选的知识库 id；数组直接落 DSL，服务端按租户复核归属。 */
const knowledgeIds = computed<string[]>(() => {
  const raw = cfg<unknown>('knowledgeBaseIds', [])
  return Array.isArray(raw) ? raw.map(String) : []
})

function toggleKnowledgeBase(id: string): void {
  const next = knowledgeIds.value.includes(id)
    ? knowledgeIds.value.filter((x) => x !== id)
    : [...knowledgeIds.value, id]
  setCfg('knowledgeBaseIds', next)
}

const modelStatus = computed<string>(() => {
  const catalog = props.modelCatalog
  if (!catalog || !catalog.loaded) return '正在读取模型清单…'
  if (!catalog.configured) return '服务端未配置 AF_LLM_*，暂时列不出模型；请先配置端点与密钥'
  if (catalog.error) return `模型清单不可用（${catalog.error}），可直接手填模型名`
  if (!catalog.models.length) return '上游未返回任何模型，可直接手填模型名'
  return `共 ${catalog.models.length} 个可用模型，从下拉选择或直接手填`
})

function setCfg(key: string, value: unknown): void {
  if (!props.node) return
  emit('update', { ...props.node, config: { ...props.node.config, [key]: value } })
}

/** 一次修改多个字段：合成一次 update，避免连续 setCfg 都基于旧的 props.node.config 互相覆盖。 */
function patchCfg(patch: Record<string, unknown>): void {
  if (!props.node) return
  emit('update', { ...props.node, config: { ...props.node.config, ...patch } })
}

/** 在已有文本末尾插入引用；非空时用一个空格隔开。 */
function appendRef(current: unknown, text: string): string {
  const cur = typeof current === 'string' ? current : ''
  if (!cur.trim()) return text
  return /\s$/.test(cur) ? `${cur}${text}` : `${cur} ${text}`
}

function insertCfgRef(key: string, text: string): void {
  setCfg(key, appendRef(cfg(key, ''), text))
}

function insertMappingRef(key: string, index: number, text: string): void {
  setMappingEntry(key, index, 'v', appendRef(mappingEntries(key)[index]?.[1] ?? '', text))
}

function insertTransformRef(index: number, text: string): void {
  setMapping(index, 'template', appendRef(mappings.value[index]?.template ?? '', text))
}

function insertCaseRef(index: number, text: string): void {
  setCase(index, 'when', appendRef(cases.value[index]?.when ?? '', text))
}

// ---------- 连接器下拉与 MCP 清单 ----------
const enabledConnectors = computed(() => props.connectors.filter((c) => c.enabled !== false))
const toolConnectors = computed(() =>
  enabledConnectors.value.filter((c) => c.type === 'HTTP' || c.type === 'MCP'),
)
const mcpConnectors = computed(() =>
  enabledConnectors.value.filter((c) => c.type === 'MCP'),
)

function connectorById(id: string): ConnectorDto | null {
  return enabledConnectors.value.find((c) => c.id === id)
    ?? props.connectors.find((c) => c.id === id)
    ?? null
}

const currentConnector = computed(() => connectorById(cfg<string>('connectorId', '')))

/** HTTP 连接器在 config.operations 中声明的操作名。 */
function operationNames(connector: ConnectorDto | null): string[] {
  const ops = (connector?.config as Record<string, unknown> | undefined)?.operations
  if (!ops || typeof ops !== 'object' || Array.isArray(ops)) return []
  return Object.keys(ops as Record<string, unknown>)
}

interface McpManifest {
  loading: boolean
  error: string | null
  tools: McpToolItem[]
  resources: McpResourceItem[]
  prompts: McpPromptItem[]
}

const mcpManifests = ref<Record<string, McpManifest>>({})

function manifestOf(id: string): McpManifest {
  return (
    mcpManifests.value[id] ?? {
      loading: false,
      error: null,
      tools: [],
      resources: [],
      prompts: [],
    }
  )
}

/** 拉取 MCP 连接的工具 / 资源 / 提示清单（数据来自已有的探测接口）。 */
async function loadMcpManifest(
  id: string,
  kinds: { tools?: boolean; resources?: boolean; prompts?: boolean } = { tools: true, resources: true, prompts: true },
): Promise<void> {
  if (!id) return
  const previous = manifestOf(id)
  mcpManifests.value = { ...mcpManifests.value, [id]: { ...previous, loading: true, error: null } }
  const failures: string[] = []
  let tools = previous.tools
  let resources = previous.resources
  let prompts = previous.prompts
  try {
    if (kinds.tools) {
      const res = await connectorApi.probeMcpTools(id)
      if (res.ok) tools = res.tools
      else failures.push(`工具：${probeErrorMessage(res.errorCode)}`)
    }
    if (kinds.resources) {
      const res = await connectorApi.probeMcpResources(id)
      if (res.ok) resources = res.resources
      else failures.push(`资源：${probeErrorMessage(res.errorCode)}`)
    }
    if (kinds.prompts) {
      const res = await connectorApi.probeMcpPrompts(id)
      if (res.ok) prompts = res.prompts
      else failures.push(`提示：${probeErrorMessage(res.errorCode)}`)
    }
    mcpManifests.value = {
      ...mcpManifests.value,
      [id]: {
        loading: false,
        error: failures.length ? failures.join('；') : null,
        tools,
        resources,
        prompts,
      },
    }
  } catch (e) {
    mcpManifests.value = {
      ...mcpManifests.value,
      [id]: {
        ...previous,
        loading: false,
        error: e instanceof Error ? e.message : '拉取清单失败',
      },
    }
  }
}

function setToolConnector(id: string): void {
  patchCfg({ connectorId: id, operation: '' })
}

const toolOperationOptions = computed<string[]>(() => {
  const connector = currentConnector.value
  if (!connector) return []
  if (connector.type === 'MCP') {
    return manifestOf(connector.id).tools.map((t) => t.name)
  }
  return operationNames(connector)
})

const mcpManifest = computed(() => {
  const connector = currentConnector.value
  if (!connector || connector.type !== 'MCP') return null
  return manifestOf(connector.id)
})

const mcpResourceOptions = computed(() => mcpManifest.value?.resources ?? [])
const mcpPromptOptions = computed(() => mcpManifest.value?.prompts ?? [])

const selectedMcpResource = computed(() => {
  const uri = cfg<string>('uri', '')
  return mcpResourceOptions.value.find((r) => r.uri === uri) ?? null
})

const selectedMcpPrompt = computed(() => {
  const name = cfg<string>('promptName', '')
  return mcpPromptOptions.value.find((p) => p.name === name) ?? null
})

const manifestPromptArgs = computed(() => selectedMcpPrompt.value?.arguments ?? [])

function setMappingValue(key: string, name: string, value: string): void {
  setCfg(key, { ...cfg<Record<string, string>>(key, {}), [name]: value })
}

function setManifestArg(name: string, value: string): void {
  setMappingValue('argumentsMapping', name, value)
}

function manifestArgValue(name: string): string {
  const raw = cfg<Record<string, string>>('argumentsMapping', {})
  return raw?.[name] ?? ''
}

function insertManifestArgRef(name: string, text: string): void {
  setManifestArg(name, appendRef(manifestArgValue(name), text))
}

const extraMcpArgs = computed(() => {
  const declared = new Set(manifestPromptArgs.value.map((a) => a.name))
  return mappingEntries('argumentsMapping')
    .map(([name, value], index) => ({ name, value, index }))
    .filter((arg) => !declared.has(arg.name))
})

// ---------- subworkflow：工作流下拉 + 固定版本下拉 ----------
const subworkflowVersions = ref<{ id: string; versionNo: number }[]>([])
const subworkflowVersionsLoading = ref(false)

async function loadSubworkflowVersions(definitionId: string): Promise<void> {
  subworkflowVersions.value = []
  if (!definitionId) return
  subworkflowVersionsLoading.value = true
  try {
    const detail = await workflowApi.detail(definitionId)
    subworkflowVersions.value = detail.versions.map((v) => ({ id: v.id, versionNo: v.versionNo }))
  } catch {
    subworkflowVersions.value = []
  } finally {
    subworkflowVersionsLoading.value = false
  }
}

function setSubworkflowDefinition(id: string): void {
  patchCfg({ definitionId: id, versionId: undefined })
  void loadSubworkflowVersions(id)
}

watch(
  () => [props.node?.key, cfg<string>('definitionId', ''), props.node?.type] as const,
  ([, definitionId, type]) => {
    if (type === 'subworkflow' && definitionId) void loadSubworkflowVersions(definitionId)
    else subworkflowVersions.value = []
  },
  { immediate: true },
)

// ---------- Agent 工具列表：结构化编辑 ----------
const AGENT_TOOL_IDEMPOTENCY = ['IDEMPOTENT', 'KEY_BASED', 'QUERYABLE', 'NONE'] as const
const toolDraft = ref<Record<number, { text: string; error: string }>>({})

const agentTools = computed<Record<string, unknown>[]>(() => {
  const raw = cfg<unknown>('tools', [])
  return Array.isArray(raw)
    ? (raw as unknown[]).filter(
        (x): x is Record<string, unknown> => Boolean(x) && typeof x === 'object' && !Array.isArray(x),
      )
    : []
})

function setAgentTools(next: Record<string, unknown>[]): void {
  setCfg('tools', next)
}

function addAgentTool(): void {
  const n = agentTools.value.length + 1
  setAgentTools([
    ...agentTools.value,
    {
      name: `tool_${n}`,
      description: '',
      connectorId: '',
      operation: '',
      parametersSchema: { type: 'object', properties: {} },
      idempotency: 'KEY_BASED',
    },
  ])
}

function updateAgentTool(index: number, patch: Record<string, unknown>): void {
  setAgentTools(
    agentTools.value.map((tool, i) => (i === index ? { ...tool, ...patch } : tool)),
  )
}

function removeAgentTool(index: number): void {
  const nextDraft: Record<number, { text: string; error: string }> = {}
  Object.entries(toolDraft.value).forEach(([k, v]) => {
    const i = Number(k)
    if (i < index) nextDraft[i] = v
    else if (i > index) nextDraft[i - 1] = v
  })
  toolDraft.value = nextDraft
  setAgentTools(agentTools.value.filter((_, i) => i !== index))
}

function schemaTextOf(tool: Record<string, unknown>, index: number): string {
  const draft = toolDraft.value[index]
  if (draft) return draft.text
  return JSON.stringify(tool.parametersSchema ?? { type: 'object', properties: {} }, null, 2)
}

function setAgentToolSchema(index: number, raw: string): void {
  const prev = toolDraft.value[index]
  try {
    const parsed = JSON.parse(raw) as unknown
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      toolDraft.value = {
        ...toolDraft.value,
        [index]: { text: raw, error: 'parametersSchema 必须是 JSON 对象' },
      }
      return
    }
    toolDraft.value = { ...toolDraft.value, [index]: { text: raw, error: '' } }
    updateAgentTool(index, { parametersSchema: parsed })
  } catch {
    toolDraft.value = {
      ...toolDraft.value,
      [index]: { text: raw, error: prev?.error || 'JSON 解析失败，未保存' },
    }
  }
}

function agentToolConnector(tool: Record<string, unknown>): ConnectorDto | null {
  return connectorById(String(tool.connectorId ?? ''))
}

function agentToolOperations(tool: Record<string, unknown>): string[] {
  const connector = agentToolConnector(tool)
  if (!connector) return []
  if (connector.type === 'MCP') return manifestOf(connector.id).tools.map((t) => t.name)
  return operationNames(connector)
}

function agentToolSchemasValidatedMessage(index: number): string {
  return toolDraft.value[index]?.error ?? ''
}

// ---------- parallel / loop 结构化子图编辑 ----------
const branchError = ref('')

const parallelEntries = computed<[string, { nodes?: unknown[]; edges?: unknown[] }][]>(() => {
  const raw = cfg<Record<string, unknown>>('branches', {})
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return []
  return Object.entries(raw).map(([name, graph]) => [
    name,
    (graph && typeof graph === 'object' ? graph : {}) as { nodes?: unknown[]; edges?: unknown[] },
  ])
})

function setParallelBranches(next: Record<string, unknown>): void {
  setCfg('branches', next)
}

function currentBranches(): Record<string, unknown> {
  const raw = cfg<Record<string, unknown>>('branches', {})
  return raw && typeof raw === 'object' && !Array.isArray(raw) ? { ...raw } : {}
}

function addParallelBranch(): void {
  const branches = currentBranches()
  let n = Object.keys(branches).length + 1
  let name = `branch${n}`
  while (name in branches) {
    n += 1
    name = `branch${n}`
  }
  branchError.value = ''
  setParallelBranches({ ...branches, [name]: defaultParallelBranch(name) })
}

function renameParallelBranch(oldName: string, raw: string): void {
  const name = raw.trim()
  if (!name || name === oldName) return
  const branches = currentBranches()
  if (name in branches) {
    branchError.value = `分支名「${name}」已存在`
    return
  }
  branchError.value = ''
  const next: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(branches)) {
    next[key === oldName ? name : key] = value
  }
  setParallelBranches(next)
}

function removeParallelBranch(name: string): void {
  const branches = currentBranches()
  delete branches[name]
  branchError.value = ''
  setParallelBranches(branches)
}

const loopBodyNodes = computed<{ key: string; type: string }[]>(() => {
  if (props.node?.type !== 'loop') return []
  const body = cfg<{ nodes?: unknown[] }>('body', {})
  const list = Array.isArray(body?.nodes) ? body.nodes : []
  return list
    .map((n) => {
      const item = n as Record<string, unknown>
      return { key: String(item.key ?? ''), type: String(item.type ?? '') }
    })
    .filter((n) => n.key)
})

/** collect 两项都是必填；用本地草稿承接输入，避免第一项还没填第二项时被父级回写清空。 */
const collectDraft = ref<{ into: string; item: string }>({ into: '', item: '' })
watch(
  () => props.node?.key,
  () => {
    const raw = cfg<{ into?: string; item?: string } | undefined>('collect', undefined)
    collectDraft.value = {
      into: typeof raw?.into === 'string' ? raw.into : '',
      item: typeof raw?.item === 'string' ? raw.item : '',
    }
  },
  { immediate: true },
)

function setLoopCollect(patch: { into?: string; item?: string }): void {
  collectDraft.value = { ...collectDraft.value, ...patch }
  const into = collectDraft.value.into.trim()
  const item = collectDraft.value.item.trim()
  if (!into || !item) {
    setCfg('collect', undefined)
    return
  }
  setCfg('collect', { into, item })
}

/** 数字配置：清空/非法输入写 undefined，避免 Number('')===0 或 NaN→null 触发后端类型错。 */
function setNumberCfg(key: string, raw: string): void {
  const n = Number(raw)
  setCfg(key, Number.isFinite(n) && n > 0 ? n : undefined)
}

/** 允许 0 的数值（temperature / minScore / memoryWindow）。 */
function setNonNegativeCfg(key: string, raw: string): void {
  if (!raw.trim()) {
    setCfg(key, undefined)
    return
  }
  const n = Number(raw)
  setCfg(key, Number.isFinite(n) && n >= 0 ? n : undefined)
}

function setName(value: string): void {
  if (!props.node) return
  emit('update', { ...props.node, name: value || undefined })
}

/** 节点超时是引擎 NodeBase 的顶层字段，不能写进 config（extra=forbid）；
 * human_gate 的审批超时才是 config.timeoutMs，在那个模板里单独用 setCfg 维护。 */
function setTimeoutMs(value: string): void {
  if (!props.node) return
  const n = Number(value)
  emit('update', {
    ...props.node,
    timeoutMs: Number.isFinite(n) && n > 0 ? n : undefined,
  })
}

// paramsMapping / resultMapping 行编辑
function mappingEntries(key: string): [string, string][] {
  return Object.entries(cfg<Record<string, string>>(key, {}))
}

function setMappingEntry(
  key: string,
  index: number,
  field: 'k' | 'v',
  value: string,
): void {
  const entries = mappingEntries(key)
  if (!entries.length) return
  if (field === 'k') entries[index][0] = value
  else entries[index][1] = value
  setCfg(key, Object.fromEntries(entries.filter(([k]) => k)))
}

function addMappingEntry(key: string): void {
  const entries = mappingEntries(key)
  entries.push([`key${entries.length + 1}`, ''])
  setCfg(key, Object.fromEntries(entries))
}

function removeMappingEntry(key: string, index: number): void {
  const entries = mappingEntries(key)
  entries.splice(index, 1)
  setCfg(key, Object.fromEntries(entries))
}

// ---------- condition ----------
interface ConditionCase {
  name: string
  when: string
}

const cases = computed<ConditionCase[]>(() => {
  const raw = cfg<ConditionCase[]>('cases', [])
  return Array.isArray(raw) ? raw : []
})

function setCase(index: number, field: keyof ConditionCase, value: string): void {
  const next = cases.value.map((c, i) => (i === index ? { ...c, [field]: value } : c))
  setCfg('cases', next)
}

function addCase(): void {
  setCfg('cases', [...cases.value, { name: `case${cases.value.length + 1}`, when: 'True' }])
}

function removeCase(index: number): void {
  setCfg('cases', cases.value.filter((_, i) => i !== index))
}

// ---------- transform ----------
interface TransformMapping {
  target: string
  template: string
}

const mappings = computed<TransformMapping[]>(() => {
  const raw = cfg<TransformMapping[]>('mappings', [])
  return Array.isArray(raw) ? raw : []
})

function setMapping(index: number, field: keyof TransformMapping, value: string): void {
  const next = mappings.value.map((m, i) => (i === index ? { ...m, [field]: value } : m))
  setCfg('mappings', next)
}

function addMapping(): void {
  setCfg('mappings', [...mappings.value, { target: 'vars.', template: '' }])
}

function removeMapping(index: number): void {
  setCfg('mappings', mappings.value.filter((_, i) => i !== index))
}

// ---------- human_gate ----------
interface Approvers {
  type: 'ROLE' | 'USERS' | 'EXPRESSION'
  role?: string
  userIds?: string[]
  expression?: string
}

const approvers = computed<Approvers>(
  () => cfg<Approvers>('approvers', { type: 'ROLE', role: 'ADMIN' }) ?? { type: 'ROLE' },
)

function patchApprovers(patch: Partial<Approvers>): void {
  setCfg('approvers', { ...approvers.value, ...patch })
}

const approverUsers = computed(() => (approvers.value.userIds ?? []).join(', '))

/** 表达式即时体检：与引擎/控制面同一套文法子集，避免「发布才知道写错」。 */
const approverExpressionProblem = computed(() =>
  approvers.value.type === 'EXPRESSION'
    ? approverExpressionError(approvers.value.expression ?? '')
    : null,
)

function setApproverUsers(raw: string): void {
  const ids = raw
    .split(',')
    .map((s) => s.trim())
    .filter(Boolean)
  patchApprovers({ userIds: ids })
}

const onTimeout = computed(
  () => cfg<{ action: string; defaultBranch?: string }>('onTimeout', { action: 'REJECT' }),
)

function patchTimeout(patch: { action?: string; defaultBranch?: string }): void {
  setCfg('onTimeout', { ...onTimeout.value, ...patch })
}

// ---------- 子图：画布入口 + 高级 JSON 编辑（loop.body / parallel.branches） ----------
const jsonDraft = ref<Record<string, string>>({})
const jsonErrors = ref<Record<string, string>>({})

watch(
  () => props.node?.key,
  () => {
    jsonDraft.value = {}
    jsonErrors.value = {}
    toolDraft.value = {}
    branchError.value = ''
  },
)

/**
 * 有解析错误时显示用户输入的原文（否则没法继续修），
 * 没有错误时始终从配置序列化——这样从子画布改完回来，文本域自然是最新的。
 */
function jsonText(key: 'body' | 'branches'): string {
  if (jsonErrors.value[key]) return jsonDraft.value[key] ?? ''
  return JSON.stringify(cfg<unknown>(key, null) ?? {}, null, 2)
}

function setJson(key: 'body' | 'branches', raw: string): void {
  jsonDraft.value = { ...jsonDraft.value, [key]: raw }
  try {
    const parsed = JSON.parse(raw) as unknown
    jsonErrors.value = { ...jsonErrors.value, [key]: '' }
    setCfg(key, parsed)
  } catch (e) {
    // 解析失败时保留用户输入，但不写回配置，避免把坏 JSON 存进草稿
    jsonErrors.value = { ...jsonErrors.value, [key]: (e as Error).message }
  }
}

/** parallel 的每个分支都是独立子图，按钮要按分支逐个给。 */
function editBranch(branch: string): void {
  if (!props.node) return
  emit('edit-subgraph', { nodeKey: props.node.key, branch })
}

function editBody(): void {
  if (!props.node) return
  emit('edit-subgraph', { nodeKey: props.node.key })
}
</script>

<template>
  <aside
    v-if="node"
    class="af-drawer"
  >
    <div class="af-drawer__head">
      <span class="mono af-accent">{{ node.type }}</span>
      <span class="af-dim">{{ node.key }}</span>
      <div class="af-spacer" />
      <button
        class="af-btn af-btn--sm"
        title="Esc"
        @click="emit('close')"
      >
        ×
      </button>
    </div>

    <p
      v-if="nodeHelp"
      class="af-drawer__help"
    >
      <span class="af-faint">{{ NODE_TYPE_LABELS[node.type] ?? node.type }} · </span>{{ nodeHelp }}
    </p>

    <div
      v-if="secretFindings.length"
      class="af-warn-box"
      role="alert"
    >
      <strong>疑似包含密钥</strong>
      <div
        v-for="(f, i) in secretFindings"
        :key="`${f.field}-${i}`"
        class="af-warn-box__line"
      >
        <span class="mono">{{ f.field }}</span> · {{ f.kind }}：<span class="mono">{{ f.preview }}</span>
      </div>
      <div class="af-warn-box__line">
        系统提示词、提示词模板会随 DSL、版本快照与执行事件保存，<strong>并不是保密位置</strong>。
        请改用模型连接或部署环境变量保存密钥，并从提示词中移除。
      </div>
    </div>

    <div
      v-if="nodeIssues.length"
      class="af-error-box"
      style="margin-bottom: 10px"
    >
      <div
        v-for="(issue, i) in nodeIssues"
        :key="i"
      >
        {{ issue.field ? `${issue.field}: ` : '' }}{{ issue.message }}
      </div>
    </div>

    <label class="af-label">显示名</label>
    <input
      class="af-input"
      :value="node.name ?? ''"
      @input="setName(($event.target as HTMLInputElement).value)"
    >

    <template v-if="node.type === 'llm'">
      <button
        class="af-btn af-btn--primary af-btn--sm"
        style="width: 100%; justify-content: center"
        @click="emit('pick-model')"
      >
        从常见模型快速接入
      </button>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 6px 0 0"
      >
        选一个常见模型，填一次 API Key 验证通过即可使用；下面的来源、provider 与 model 仍可手动精调。
      </p>

      <label class="af-label">模型来源</label>
      <select
        class="af-select"
        :value="connectionId"
        @change="setSource(($event.target as HTMLSelectElement).value)"
      >
        <option value="">
          进程默认（AF_LLM_*）
        </option>
        <option
          v-for="c in llmConnections ?? []"
          :key="c.id"
          :value="c.id"
        >
          {{ c.name }}{{ c.models.length ? `（${c.models.length} 个模型）` : '' }}
        </option>
      </select>
      <p
        v-if="!(llmConnections ?? []).length"
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        还没有模型连接。到「连接器」页新建一条「模型接入」，填 Base URL 与 API Key 后即可在这里选用。
      </p>

      <template v-if="activeConnection">
        <label class="af-label">model</label>
        <input
          class="af-input mono"
          :value="cfg('model', '')"
          list="af-connection-models"
          :placeholder="activeConnection.models.length ? '从列表选择，或直接填模型名' : '该连接还没有模型清单，填一个模型名'"
          @input="setCfg('model', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-connection-models">
          <option
            v-for="m in activeConnection.models"
            :key="m"
            :value="m"
          />
        </datalist>
        <ModelFactsChips
          :model="cfg('model', '')"
          :items="capabilityItems"
          :current-max-tokens="cfg('maxTokens', 1024)"
          @apply-max-tokens="setCfg('maxTokens', $event)"
        />
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          <template v-if="activeConnection.models.length">
            连接 <span class="mono">{{ activeConnection.name }}</span> 提供 {{ activeConnection.models.length }} 个候选；清单外的模型名也可直接填。
          </template>
          <template v-else>
            连接 <span class="mono">{{ activeConnection.name }}</span> 还没有模型清单；点右边让服务端用已保存的密钥拉一次（也能顺带验证 Key 是否正确），或直接填模型名。
            <button
              class="af-btn af-btn--sm"
              style="margin-left: 6px"
              @click="emit('probe-models', activeConnection.id)"
            >
              立即拉取模型
            </button>
          </template>
        </p>
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 2px 0 0"
        >
          端点与密钥由服务端解密注入，画布只持连接 id。
        </p>
      </template>

      <template v-else>
        <label class="af-label">provider</label>
        <select
          class="af-select"
          :value="cfg('provider', 'openai-compatible')"
          @change="setCfg('provider', ($event.target as HTMLSelectElement).value)"
        >
          <option
            v-for="p in LLM_PROVIDERS"
            :key="p"
            :value="p"
          >
            {{ LLM_PROVIDER_LABELS[p] }}
          </option>
        </select>
        <label class="af-label">model</label>
        <input
          class="af-input mono"
          :value="cfg('model', '')"
          list="af-llm-models"
          placeholder="从列表选择，或直接填模型名"
          @input="setCfg('model', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-llm-models">
          <option
            v-for="m in modelOptions"
            :key="m"
            :value="m"
          />
        </datalist>
        <ModelFactsChips
          :model="cfg('model', '')"
          :items="capabilityItems"
          :current-max-tokens="cfg('maxTokens', 1024)"
          @apply-max-tokens="setCfg('maxTokens', $event)"
        />
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          <template v-if="modelWillFallback">
            <span class="af-accent">→ 实际下发：服务端默认模型（AF_LLM_MODEL）</span>；占位模型名不会被发送。
          </template>
          <template v-else>
            → 实际下发：<span class="mono af-accent">{{ cfg('model', '') }}</span>
          </template>
        </p>
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 2px 0 0"
        >
          {{ modelStatus }}
        </p>
      </template>
      <label class="af-label">systemPrompt（可选）</label>
      <div class="af-field-head">
        <span
          class="af-faint"
          style="font-size: 11px"
        >作为 system 消息发送；不要在这里写密钥</span>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('systemPrompt', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="3"
        :value="cfg('systemPrompt', '')"
        @input="setCfg('systemPrompt', ($event.target as HTMLTextAreaElement).value)"
      />
      <div class="af-field-head">
        <label class="af-label">promptTemplate（Jinja2 沙箱）</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('promptTemplate', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="6"
        :value="cfg('promptTemplate', '')"
        @input="setCfg('promptTemplate', ($event.target as HTMLTextAreaElement).value)"
      />
      <label class="af-label">maxTokens</label>
      <input
        class="af-input mono"
        type="number"
        :value="cfg('maxTokens', 1024)"
        @input="setNumberCfg('maxTokens', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">temperature</label>
      <input
        class="af-input mono"
        type="number"
        step="0.1"
        min="0"
        max="2"
        :value="cfg('temperature', 0.7)"
        @input="setNonNegativeCfg('temperature', ($event.target as HTMLInputElement).value)"
      >
    </template>

    <template v-else-if="node.type === 'retrieval'">
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.7; margin: 0 0 10px"
      >
        从勾选的知识库里做真实检索；命中的原文片段写进
        <span class="mono">output.text</span> / <span class="mono">output.results</span>，
        下游 llm 节点的提示词里用 <span class="mono">nodes.xxx.output.text</span> 引用即可。
      </p>
      <label class="af-label">知识库（可多选）</label>
      <div
        v-if="(knowledgeBases ?? []).length"
        style="border: 1px solid var(--af-border); border-radius: var(--af-radius); overflow: hidden"
      >
        <label
          v-for="kb in knowledgeBases ?? []"
          :key="kb.id"
          style="display: flex; align-items: center; gap: 8px; padding: 7px 9px; border-bottom: 1px solid var(--af-border); font-size: 12px; cursor: pointer"
        >
          <input
            type="checkbox"
            :checked="knowledgeIds.includes(kb.id)"
            @change="toggleKnowledgeBase(kb.id)"
          >
          <span>{{ kb.name }}</span>
          <span class="af-spacer" />
          <span class="af-faint">{{ kb.documentCount }} 文档</span>
        </label>
      </div>
      <div
        v-else
        class="af-panel"
        style="padding: 10px; font-size: 12px"
      >
        还没有知识库。先去「知识库」页导入文档，再回来勾选。
        <button
          class="af-btn af-btn--sm"
          style="margin-left: 8px"
          @click="emit('open-knowledge')"
        >
          去导入文档
        </button>
      </div>
      <p
        v-if="!knowledgeIds.length"
        class="af-error-box"
        style="margin-top: 8px"
      >
        至少选择一个知识库，否则这个节点发布时会被校验拦下。
      </p>
      <div class="af-field-head">
        <label class="af-label">queryTemplate（Jinja2 沙箱）</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('queryTemplate', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="3"
        :value="cfg('queryTemplate', '')"
        @input="setCfg('queryTemplate', ($event.target as HTMLTextAreaElement).value)"
      />
      <label class="af-label">检索模式</label>
      <select
        class="af-select"
        :value="cfg('retrievalMode', 'lexical')"
        @change="setCfg('retrievalMode', ($event.target as HTMLSelectElement).value)"
      >
        <option value="lexical">
          lexical · 本地 BM25 词法
        </option>
        <option value="vector">
          vector · pgvector 语义
        </option>
        <option value="hybrid">
          hybrid · 词法+语义 RRF 融合
        </option>
      </select>
      <label class="af-label">topK</label>
      <input
        class="af-input mono"
        type="number"
        min="1"
        max="50"
        :value="cfg('topK', 5)"
        @input="setNumberCfg('topK', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">minScore（0~1，仅词法路）</label>
      <input
        class="af-input mono"
        type="number"
        step="0.05"
        min="0"
        max="1"
        :value="cfg('minScore', 0)"
        @input="setNonNegativeCfg('minScore', ($event.target as HTMLInputElement).value)"
      >
      <label
        style="display: flex; align-items: center; gap: 8px; font-size: 12px; cursor: pointer; margin-top: 10px"
      >
        <input
          type="checkbox"
          :checked="cfg('rerank', false)"
          @change="setCfg('rerank', ($event.target as HTMLInputElement).checked)"
        >
        <span>rerank 精排（需配置 AF_RERANK_*，先放大召回再精排截断）</span>
      </label>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6"
      >
        lexical 评分是本地 BM25 相关度（中文按字与二元组）；vector/hybrid 需进程配置
        AF_EMBEDDING_*，首次查询按内容哈希懒建向量索引，hybrid 用 RRF 融合两路名次。
      </p>
    </template>

    <template v-else-if="node.type === 'tool'">
      <label class="af-label">connectorId（连接器）</label>
      <select
        class="af-select"
        :value="cfg('connectorId', '')"
        @change="setToolConnector(($event.target as HTMLSelectElement).value)"
      >
        <option value="">
          请选择连接器
        </option>
        <option
          v-for="c in toolConnectors"
          :key="c.id"
          :value="c.id"
        >
          {{ c.name }}（{{ c.type === 'MCP' ? 'MCP' : 'HTTP' }}）
        </option>
        <option
          v-if="cfg('connectorId', '') && !toolConnectors.some((c) => c.id === cfg('connectorId', ''))"
          :value="cfg('connectorId', '')"
        >
          {{ cfg('connectorId', '') }}（不在当前可用列表）
        </option>
      </select>
      <p
        v-if="!toolConnectors.length"
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        还没有 HTTP / MCP 连接器。先把连接器页的连接器建好并启用，这里才能下拉选择。
      </p>
      <div class="af-field-head">
        <label class="af-label">operation</label>
        <button
          v-if="currentConnector?.type === 'MCP'"
          type="button"
          class="af-btn af-btn--sm"
          :disabled="mcpManifest?.loading"
          @click="currentConnector && loadMcpManifest(currentConnector.id, { tools: true })"
        >
          {{ mcpManifest?.loading ? '拉取中…' : '拉取工具清单' }}
        </button>
      </div>
      <input
        class="af-input mono"
        list="af-tool-operations"
        :value="cfg('operation', '')"
        placeholder="选择或填写操作名 / 工具名"
        @input="setCfg('operation', ($event.target as HTMLInputElement).value)"
      >
      <datalist id="af-tool-operations">
        <option
          v-for="op in toolOperationOptions"
          :key="op"
          :value="op"
        />
      </datalist>
      <p
        v-if="mcpManifest?.error"
        class="af-faint"
        style="font-size: 11px; margin: 4px 0 0; color: var(--af-danger)"
      >
        {{ mcpManifest.error }}
      </p>
      <div
        class="af-faint"
        style="font-size: 11px; margin-bottom: 6px"
      >
        HTTP 连接器从 operations 声明的操作名选择；MCP 连接器可先拉取工具清单再选择。
      </div>
      <label class="af-label">paramsMapping</label>
      <div
        v-for="([k, v], i) in mappingEntries('paramsMapping')"
        :key="i"
        class="af-mapping-row"
      >
        <input
          class="af-input mono"
          :value="k"
          placeholder="参数名"
          @input="setMappingEntry('paramsMapping', i, 'k', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="v"
          placeholder="{{ vars.x }}"
          @input="setMappingEntry('paramsMapping', i, 'v', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertMappingRef('paramsMapping', i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          @click="removeMappingEntry('paramsMapping', i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addMappingEntry('paramsMapping')"
      >
        + 参数
      </button>
    </template>

    <template v-else-if="node.type === 'mcp'">
      <label class="af-label">connectorId（MCP 连接器）</label>
      <select
        class="af-select"
        :value="cfg('connectorId', '')"
        @change="setCfg('connectorId', ($event.target as HTMLSelectElement).value)"
      >
        <option value="">
          请选择 MCP 连接器
        </option>
        <option
          v-for="c in mcpConnectors"
          :key="c.id"
          :value="c.id"
        >
          {{ c.name }}
        </option>
        <option
          v-if="cfg('connectorId', '') && !mcpConnectors.some((c) => c.id === cfg('connectorId', ''))"
          :value="cfg('connectorId', '')"
        >
          {{ cfg('connectorId', '') }}（不在当前可用列表）
        </option>
      </select>
      <p
        v-if="!mcpConnectors.length"
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        还没有启用的 MCP 连接器。到「连接器」页新建 MCP 连接后再回来选择。
      </p>
      <button
        v-if="currentConnector?.type === 'MCP'"
        type="button"
        class="af-btn af-btn--sm"
        style="width: 100%; justify-content: center; margin-top: 6px"
        :disabled="mcpManifest?.loading"
        @click="currentConnector && loadMcpManifest(currentConnector.id)"
      >
        {{ mcpManifest?.loading ? '拉取中…' : '拉取 MCP 清单（资源 / 提示）' }}
      </button>
      <p
        v-if="mcpManifest?.error"
        class="af-faint"
        style="font-size: 11px; margin: 4px 0 0; color: var(--af-danger)"
      >
        {{ mcpManifest.error }}
      </p>
      <p
        v-else-if="mcpManifest && !mcpManifest.loading"
        class="af-faint"
        style="font-size: 11px; margin: 4px 0 0"
      >
        已拉取 {{ mcpManifest.resources.length }} 个资源、{{ mcpManifest.prompts.length }} 个提示
      </p>
      <label class="af-label">capability</label>
      <select
        class="af-select"
        :value="cfg('capability', 'resource')"
        @change="setCfg('capability', ($event.target as HTMLSelectElement).value)"
      >
        <option value="resource">
          资源读取（resources/read）
        </option>
        <option value="prompt">
          提示模板（prompts/get）
        </option>
      </select>
      <template v-if="cfg('capability', 'resource') === 'resource'">
        <div class="af-field-head">
          <label class="af-label">uri</label>
          <RefPicker
            :variables="variables"
            :upstream="upstreamNodes"
            @pick="insertCfgRef('uri', $event)"
          />
        </div>
        <input
          class="af-input mono"
          list="af-mcp-resources"
          :value="cfg('uri', '')"
          placeholder="test://doc 或 {{ vars.doc }}"
          @input="setCfg('uri', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-mcp-resources">
          <option
            v-for="r in mcpResourceOptions"
            :key="r.uri"
            :value="r.uri"
          >
            {{ r.name }}
          </option>
        </datalist>
        <p
          v-if="selectedMcpResource"
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          {{ selectedMcpResource.name }}<template v-if="selectedMcpResource.mimeType">
            · {{ selectedMcpResource.mimeType }}
          </template>
          <template v-if="selectedMcpResource.description">
            · {{ selectedMcpResource.description }}
          </template>
        </p>
        <p
          v-else-if="mcpResourceOptions.length"
          class="af-faint"
          style="font-size: 11px; margin: 4px 0 0"
        >
          从下拉选择资源，或直接填写自定义 uri。
        </p>
      </template>
      <template v-else>
        <label class="af-label">promptName</label>
        <input
          class="af-input mono"
          list="af-mcp-prompts"
          :value="cfg('promptName', '')"
          placeholder="从清单选择提示模板"
          @input="setCfg('promptName', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-mcp-prompts">
          <option
            v-for="p in mcpPromptOptions"
            :key="p.name"
            :value="p.name"
          >
            {{ p.description }}
          </option>
        </datalist>
        <p
          v-if="selectedMcpPrompt"
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          {{ selectedMcpPrompt.description || '（无描述）' }}
        </p>
        <label class="af-label">argumentsMapping</label>
        <div
          v-for="arg in manifestPromptArgs"
          :key="arg.name"
          class="af-mapping-row"
        >
          <span
            class="mono af-dim af-mapping-row__key"
            :title="arg.description || arg.name"
          >{{ arg.name }}<span
            v-if="arg.required"
            class="af-danger"
          >*</span></span>
          <input
            class="af-input mono"
            :value="manifestArgValue(arg.name)"
            :placeholder="arg.description || '{{ vars.x }}'"
            @input="setManifestArg(arg.name, ($event.target as HTMLInputElement).value)"
          >
          <RefPicker
            :variables="variables"
            :upstream="upstreamNodes"
            @pick="insertManifestArgRef(arg.name, $event)"
          />
        </div>
        <div
          v-for="arg in extraMcpArgs"
          :key="`extra-${arg.name}-${arg.index}`"
          class="af-mapping-row"
        >
          <input
            class="af-input mono"
            :value="arg.name"
            placeholder="参数名"
            @input="setMappingEntry('argumentsMapping', arg.index, 'k', ($event.target as HTMLInputElement).value)"
          >
          <input
            class="af-input mono"
            :value="arg.value"
            placeholder="{{ vars.x }}"
            @input="setMappingEntry('argumentsMapping', arg.index, 'v', ($event.target as HTMLInputElement).value)"
          >
          <RefPicker
            :variables="variables"
            :upstream="upstreamNodes"
            @pick="insertMappingRef('argumentsMapping', arg.index, $event)"
          />
          <button
            class="af-btn af-btn--sm"
            @click="removeMappingEntry('argumentsMapping', arg.index)"
          >
            ×
          </button>
        </div>
        <button
          class="af-btn af-btn--sm"
          @click="addMappingEntry('argumentsMapping')"
        >
          + 参数
        </button>
      </template>
      <div
        class="af-faint"
        style="font-size: 11px; margin-bottom: 6px"
      >
        uri / 提示名来自 MCP 连接清单；MCP 工具调用仍用 Tool 节点。
      </div>
    </template>

    <template v-else-if="node.type === 'end'">
      <label class="af-label">resultMapping</label>
      <div
        v-for="([k, v], i) in mappingEntries('resultMapping')"
        :key="i"
        class="af-mapping-row"
      >
        <input
          class="af-input mono"
          :value="k"
          placeholder="输出名"
          @input="setMappingEntry('resultMapping', i, 'k', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="v"
          placeholder="{{ nodes.x.output.text }}"
          @input="setMappingEntry('resultMapping', i, 'v', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertMappingRef('resultMapping', i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          @click="removeMappingEntry('resultMapping', i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addMappingEntry('resultMapping')"
      >
        + 映射
      </button>
    </template>

    <template v-else-if="node.type === 'condition'">
      <label class="af-label">cases（命中即走同名出边）</label>
      <div
        v-for="(c, i) in cases"
        :key="i"
        style="display: flex; gap: 6px; margin-bottom: 4px"
      >
        <input
          class="af-input mono"
          :value="c.name"
          placeholder="case 名"
          @input="setCase(i, 'name', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="c.when"
          placeholder="表达式，如 vars.n > 3"
          @input="setCase(i, 'when', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          expression
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCaseRef(i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          title="删除该 case"
          @click="removeCase(i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addCase()"
      >
        + case
      </button>
      <label class="af-label">elseBranch</label>
      <input
        class="af-input mono"
        :value="cfg('elseBranch', 'default')"
        @input="setCfg('elseBranch', ($event.target as HTMLInputElement).value)"
      >
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        when 由受限表达式求值（可用 vars.* / nodes.*，无 import / eval）。出边属于哪条分支，在画布底部选中连线后设置。
      </p>
    </template>

    <template v-else-if="node.type === 'transform'">
      <label class="af-label">mappings（target 写回 vars.*）</label>
      <div
        v-for="(m, i) in mappings"
        :key="i"
        class="af-mapping-row"
      >
        <input
          class="af-input mono"
          :value="m.target"
          placeholder="vars.summary"
          @input="setMapping(i, 'target', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="m.template"
          placeholder="{{ vars.x }}"
          @input="setMapping(i, 'template', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertTransformRef(i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          title="删除该映射"
          @click="removeMapping(i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addMapping()"
      >
        + 映射
      </button>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        target 是变量定义，不必先在工作流变量里声明；template 走 Jinja2 沙箱。
      </p>
    </template>

    <template v-else-if="node.type === 'human_gate'">
      <label class="af-label">审批人规则</label>
      <select
        class="af-select"
        :value="approvers.type"
        @change="patchApprovers({ type: ($event.target as HTMLSelectElement).value as Approvers['type'] })"
      >
        <option
          v-for="t in APPROVER_TYPES"
          :key="t"
          :value="t"
        >
          {{ APPROVER_TYPE_LABELS[t] }}
        </option>
      </select>
      <template v-if="approvers.type === 'ROLE'">
        <label class="af-label">角色</label>
        <select
          class="af-select"
          :value="approvers.role ?? 'ADMIN'"
          @change="patchApprovers({ role: ($event.target as HTMLSelectElement).value })"
        >
          <option
            v-for="r in APPROVER_ROLES"
            :key="r"
            :value="r"
          >
            {{ r }}
          </option>
        </select>
      </template>
      <template v-else-if="approvers.type === 'USERS'">
        <label class="af-label">用户 id（逗号分隔）</label>
        <input
          class="af-input mono"
          :value="approverUsers"
          placeholder="u-editor, u-admin"
          @input="setApproverUsers(($event.target as HTMLInputElement).value)"
        >
      </template>
      <template v-else-if="approvers.type === 'EXPRESSION'">
        <label class="af-label">审批人表达式</label>
        <textarea
          class="af-textarea mono"
          rows="3"
          :value="approvers.expression ?? ''"
          placeholder="user.rank >= 3 and user.id != &quot;u-1&quot;"
          @input="patchApprovers({ expression: ($event.target as HTMLTextAreaElement).value })"
        />
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          挂起瞬间按「空间成员 + 平台管理员」逐个求值，命中者进入审批人快照。
          可用：<code>user.id</code> <code>user.role</code> <code>user.rank</code>
          <code>user.platformAdmin</code> <code>space.id</code>，支持比较、
          <code>in</code>、<code>and/or/not</code> 与列表字面量（不支持函数调用）。
          资源名填错会在发布时被引擎拒绝。
        </p>
        <p
          v-if="approverExpressionProblem"
          class="af-danger"
          style="font-size: 11px; margin: 4px 0 0"
        >
          {{ approverExpressionProblem }}
        </p>
      </template>
      <div class="af-field-head">
        <label class="af-label">提示词</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('promptTemplate', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="4"
        :value="cfg('promptTemplate', '')"
        @input="setCfg('promptTemplate', ($event.target as HTMLTextAreaElement).value)"
      />
      <label class="af-label">超时（毫秒，最短 60000）</label>
      <input
        class="af-input mono"
        type="number"
        :value="cfg('timeoutMs', 86400000)"
        @input="setNumberCfg('timeoutMs', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">超时动作</label>
      <select
        class="af-select"
        :value="onTimeout.action"
        @change="patchTimeout({ action: ($event.target as HTMLSelectElement).value })"
      >
        <option
          v-for="a in TIMEOUT_ACTIONS"
          :key="a"
          :value="a"
        >
          {{ TIMEOUT_ACTION_LABELS[a] }}
        </option>
      </select>
      <template v-if="onTimeout.action === 'DEFAULT_BRANCH'">
        <label class="af-label">默认分支名</label>
        <input
          class="af-input mono"
          :value="onTimeout.defaultBranch ?? ''"
          placeholder="approved"
          @input="patchTimeout({ defaultBranch: ($event.target as HTMLInputElement).value })"
        >
      </template>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        审批人快照在发起时冻结；出边只能连 approved / rejected 两条分支。审批节点不能放进 loop / parallel 子图。
      </p>
    </template>

    <template v-else-if="node.type === 'subworkflow'">
      <label class="af-label">definitionId（被调用工作流）</label>
      <select
        class="af-select"
        :value="cfg('definitionId', '')"
        @change="setSubworkflowDefinition(($event.target as HTMLSelectElement).value)"
      >
        <option value="">
          请选择工作流
        </option>
        <option
          v-for="w in workflowOptions"
          :key="w.id"
          :value="w.id"
        >
          {{ w.name }}（{{ w.id }}）
        </option>
        <option
          v-if="cfg('definitionId', '') && !workflowOptions.some((w) => w.id === cfg('definitionId', ''))"
          :value="cfg('definitionId', '')"
        >
          {{ cfg('definitionId', '') }}（不在当前列表）
        </option>
      </select>
      <p
        v-if="!workflowOptions.length"
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        当前空间还没有其他工作流可选；先新建并发布目标工作流，这里会自动列出。
      </p>
      <label class="af-label">版本策略</label>
      <select
        class="af-select"
        :value="cfg('versionPolicy', 'LATEST_PUBLISHED')"
        @change="setCfg('versionPolicy', ($event.target as HTMLSelectElement).value)"
      >
        <option
          v-for="p in SUBWORKFLOW_VERSION_POLICIES"
          :key="p"
          :value="p"
        >
          {{ p }}（{{ SUBWORKFLOW_VERSION_POLICY_LABELS[p] }}）
        </option>
      </select>
      <template v-if="cfg<string>('versionPolicy', 'LATEST_PUBLISHED') === 'FIXED'">
        <label class="af-label">versionId（固定版本）</label>
        <input
          class="af-input mono"
          list="af-subwf-versions"
          :value="cfg('versionId', '')"
          :placeholder="subworkflowVersionsLoading ? '正在读取版本…' : '从下拉选择版本，或直接填写 id'"
          @input="setCfg('versionId', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-subwf-versions">
          <option
            v-for="v in subworkflowVersions"
            :key="v.id"
            :value="v.id"
          >
            v{{ v.versionNo }} · {{ v.id.slice(0, 8) }}
          </option>
        </datalist>
      </template>
      <label class="af-label">inputMapping</label>
      <div
        v-for="([k, v], i) in mappingEntries('inputMapping')"
        :key="`in-${i}`"
        class="af-mapping-row"
      >
        <input
          class="af-input mono"
          :value="k"
          placeholder="目标变量"
          @input="setMappingEntry('inputMapping', i, 'k', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="v"
          placeholder="{{ vars.x }}"
          @input="setMappingEntry('inputMapping', i, 'v', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertMappingRef('inputMapping', i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          @click="removeMappingEntry('inputMapping', i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addMappingEntry('inputMapping')"
      >
        + 入参
      </button>
      <label class="af-label">outputMapping</label>
      <div
        v-for="([k, v], i) in mappingEntries('outputMapping')"
        :key="`out-${i}`"
        class="af-mapping-row"
      >
        <input
          class="af-input mono"
          :value="k"
          placeholder="输出名"
          @input="setMappingEntry('outputMapping', i, 'k', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="v"
          placeholder="{{ nodes.sub.output.x }}"
          @input="setMappingEntry('outputMapping', i, 'v', ($event.target as HTMLInputElement).value)"
        >
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertMappingRef('outputMapping', i, $event)"
        />
        <button
          class="af-btn af-btn--sm"
          @click="removeMappingEntry('outputMapping', i)"
        >
          ×
        </button>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addMappingEntry('outputMapping')"
      >
        + 出参
      </button>
    </template>

    <template v-else-if="node.type === 'loop'">
      <div class="af-field-head">
        <label class="af-label">itemsExpression（表达式）</label>
        <RefPicker
          expression
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('itemsExpression', $event)"
        />
      </div>
      <input
        class="af-input mono"
        :value="cfg('itemsExpression', '[]')"
        placeholder="vars.items"
        @input="setCfg('itemsExpression', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">itemVar / indexVar</label>
      <div style="display: flex; gap: 6px">
        <input
          class="af-input mono"
          :value="cfg('itemVar', 'item')"
          @input="setCfg('itemVar', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          :value="cfg('indexVar', 'index')"
          @input="setCfg('indexVar', ($event.target as HTMLInputElement).value)"
        >
      </div>
      <label class="af-label">maxIterations / concurrency</label>
      <div style="display: flex; gap: 6px">
        <input
          class="af-input mono"
          type="number"
          min="1"
          max="1000"
          :value="cfg('maxIterations', 100)"
          @input="setNumberCfg('maxIterations', ($event.target as HTMLInputElement).value)"
        >
        <input
          class="af-input mono"
          type="number"
          min="1"
          max="16"
          :value="cfg('concurrency', 1)"
          @input="setNumberCfg('concurrency', ($event.target as HTMLInputElement).value)"
        >
      </div>
      <label class="af-label">汇总结果（可选 collect）</label>
      <div style="display: flex; gap: 6px">
        <input
          class="af-input mono"
          :value="collectDraft.into"
          placeholder="写入变量 into，如 results"
          @input="setLoopCollect({ into: ($event.target as HTMLInputElement).value })"
        >
        <input
          class="af-input mono"
          :value="collectDraft.item"
          placeholder="元素模板，如 {{ vars.item }}"
          @input="setLoopCollect({ item: ($event.target as HTMLInputElement).value })"
        >
      </div>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 8px"
      >
        两项都填写才会启用汇总（into 写回变量名，item 是每轮结果的模板）。
      </p>
      <label class="af-label">body 子图（循环体）</label>
      <div class="af-subgraph-card">
        <div
          v-for="n in loopBodyNodes"
          :key="n.key"
          class="af-subgraph-row"
        >
          <span class="mono">{{ n.key }}</span>
          <span class="af-faint mono">{{ n.type }}</span>
        </div>
        <p
          v-if="!loopBodyNodes.length"
          class="af-faint"
          style="font-size: 11px; margin: 0 0 6px"
        >
          循环体为空：进入子画布添加节点（至少两个节点）。
        </p>
        <button
          class="af-btn af-btn--sm af-btn--primary"
          @click="editBody"
        >
          在画布中编辑
        </button>
      </div>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 8px"
      >
        子图内可直接用 {{ `vars.${cfg('itemVar', 'item')}` }} / {{ `vars.${cfg('indexVar', 'index')}` }}，不必声明。
      </p>
      <details class="af-advanced-json">
        <summary>高级：直接编辑 body JSON</summary>
        <textarea
          class="af-textarea mono"
          rows="10"
          spellcheck="false"
          :value="jsonText('body')"
          @input="setJson('body', ($event.target as HTMLTextAreaElement).value)"
        />
        <p
          v-if="jsonErrors.body"
          class="af-accent"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          JSON 未生效：{{ jsonErrors.body }}
        </p>
        <p
          v-else
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          与子画布双向同步；解析失败时不会写回，草稿保持上一份有效值。
        </p>
      </details>
    </template>

    <template v-else-if="node.type === 'parallel'">
      <label class="af-label">join</label>
      <select
        class="af-select"
        :value="cfg('join', 'all')"
        @change="setCfg('join', ($event.target as HTMLSelectElement).value)"
      >
        <option
          v-for="j in PARALLEL_JOIN_POLICIES"
          :key="j"
          :value="j"
        >
          {{ j }}（{{ PARALLEL_JOIN_LABELS[j] }}）
        </option>
      </select>
      <label class="af-label">maxConcurrency</label>
      <input
        class="af-input mono"
        type="number"
        min="1"
        max="16"
        :value="cfg('maxConcurrency', 4)"
        @input="setNumberCfg('maxConcurrency', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">branches（至少两个分支）</label>
      <div
        v-for="[name, graph] in parallelEntries"
        :key="name"
        class="af-branch-card"
      >
        <div class="af-subgraph-row">
          <span class="mono af-dim">{{ name }}</span>
          <input
            class="af-input mono af-branch-card__name"
            :value="name"
            placeholder="重命名"
            :title="`重命名分支 ${name}`"
            @change="renameParallelBranch(name, ($event.target as HTMLInputElement).value)"
          >
          <span
            class="af-faint" 
            style="font-size: 11px"
          >{{ graph.nodes?.length ?? 0 }} 节点</span>
          <button
            class="af-btn af-btn--sm af-btn--primary"
            @click="editBranch(name)"
          >
            在画布中编辑
          </button>
          <button
            class="af-btn af-btn--sm"
            :title="`删除分支 ${name}`"
            @click="removeParallelBranch(name)"
          >
            删除
          </button>
        </div>
      </div>
      <p
        v-if="!parallelEntries.length"
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        还没有分支。并行节点至少需要两个分支，点击下方按钮添加。
      </p>
      <p
        v-if="branchError"
        class="af-danger"
        style="font-size: 11px; margin: 4px 0 0"
      >
        {{ branchError }}
      </p>
      <button
        class="af-btn af-btn--sm"
        style="margin-top: 6px"
        @click="addParallelBranch"
      >
        + 添加分支
      </button>
      <details class="af-advanced-json">
        <summary>高级：直接编辑 branches JSON</summary>
        <textarea
          class="af-textarea mono"
          rows="12"
          spellcheck="false"
          :value="jsonText('branches')"
          @input="setJson('branches', ($event.target as HTMLTextAreaElement).value)"
        />
        <p
          v-if="jsonErrors.branches"
          class="af-accent"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          JSON 未生效：{{ jsonErrors.branches }}
        </p>
        <p
          v-else
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          每个分支一张独立子图（无 start，必须有一个 end）；与子画布双向同步。
        </p>
      </details>
    </template>

    <template v-else-if="node.type === 'agent'">
      <button
        class="af-btn af-btn--primary af-btn--sm"
        style="width: 100%; justify-content: center"
        @click="emit('pick-model')"
      >
        从常见模型快速接入
      </button>
      <label class="af-label">模型来源</label>
      <select
        class="af-select"
        :value="connectionId"
        @change="setSource(($event.target as HTMLSelectElement).value)"
      >
        <option value="">
          进程默认（AF_LLM_*）
        </option>
        <option
          v-for="c in llmConnections ?? []"
          :key="c.id"
          :value="c.id"
        >
          {{ c.name }}{{ c.models.length ? `（${c.models.length} 个模型）` : '' }}
        </option>
      </select>
      <template v-if="activeConnection">
        <label class="af-label">model</label>
        <input
          class="af-input mono"
          :value="cfg('model', '')"
          list="af-agent-connection-models"
          :placeholder="activeConnection.models.length ? '从列表选择，或直接填模型名' : '该连接还没有模型清单，填一个模型名'"
          @input="setCfg('model', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-agent-connection-models">
          <option
            v-for="m in activeConnection.models"
            :key="m"
            :value="m"
          />
        </datalist>
        <ModelFactsChips
          :model="cfg('model', '')"
          :items="capabilityItems"
          :current-max-tokens="cfg('maxTokens', 1024)"
          @apply-max-tokens="setCfg('maxTokens', $event)"
        />
        <p
          v-if="!activeConnection.models.length"
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          连接 <span class="mono">{{ activeConnection.name }}</span> 还没有模型清单。
          <button
            class="af-btn af-btn--sm"
            style="margin-left: 6px"
            @click="emit('probe-models', activeConnection.id)"
          >
            立即拉取模型
          </button>
        </p>
      </template>
      <template v-else>
        <label class="af-label">provider</label>
        <select
          class="af-select"
          :value="cfg('provider', 'openai-compatible')"
          @change="setCfg('provider', ($event.target as HTMLSelectElement).value)"
        >
          <option
            v-for="p in LLM_PROVIDERS"
            :key="p"
            :value="p"
          >
            {{ LLM_PROVIDER_LABELS[p] }}
          </option>
        </select>
        <label class="af-label">model</label>
        <input
          class="af-input mono"
          :value="cfg('model', '')"
          list="af-agent-models"
          placeholder="从列表选择，或直接填模型名"
          @input="setCfg('model', ($event.target as HTMLInputElement).value)"
        >
        <datalist id="af-agent-models">
          <option
            v-for="m in modelOptions"
            :key="m"
            :value="m"
          />
        </datalist>
        <ModelFactsChips
          :model="cfg('model', '')"
          :items="capabilityItems"
          :current-max-tokens="cfg('maxTokens', 1024)"
          @apply-max-tokens="setCfg('maxTokens', $event)"
        />
        <p
          class="af-faint"
          style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
        >
          {{ modelStatus }}
        </p>
      </template>
      <div class="af-field-head">
        <label class="af-label">系统提示词（可选）</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('systemPrompt', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="3"
        :value="cfg('systemPrompt', '')"
        @input="setCfg('systemPrompt', ($event.target as HTMLTextAreaElement).value)"
      />
      <div class="af-field-head">
        <label class="af-label">用户输入模板</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('userPromptTemplate', $event)"
        />
      </div>
      <textarea
        class="af-textarea"
        rows="2"
        :value="cfg('userPromptTemplate', '{{ vars.question }}')"
        @input="setCfg('userPromptTemplate', ($event.target as HTMLTextAreaElement).value)"
      />
      <div style="display: grid; grid-template-columns: 1fr 1fr; gap: 8px">
        <div>
          <label class="af-label">最大步数</label>
          <input
            class="af-input mono"
            type="number"
            :value="cfg('maxSteps', 8)"
            @input="setNumberCfg('maxSteps', ($event.target as HTMLInputElement).value)"
          >
        </div>
        <div>
          <label class="af-label">单步 maxTokens</label>
          <input
            class="af-input mono"
            type="number"
            :value="cfg('maxTokens', 1024)"
            @input="setNumberCfg('maxTokens', ($event.target as HTMLInputElement).value)"
          >
        </div>
        <div>
          <label class="af-label">温度</label>
          <input
            class="af-input mono"
            type="number"
            step="0.1"
            :value="cfg('temperature', 0.2)"
            @input="setNonNegativeCfg('temperature', ($event.target as HTMLInputElement).value)"
          >
        </div>
        <div>
          <label class="af-label">记忆窗口（轮）</label>
          <input
            class="af-input mono"
            type="number"
            :value="cfg('memoryWindow', 6)"
            @input="setNonNegativeCfg('memoryWindow', ($event.target as HTMLInputElement).value)"
          >
        </div>
      </div>
      <label class="af-label">工具选择策略</label>
      <select
        class="af-select"
        :value="cfg('toolChoice', 'auto')"
        @change="setCfg('toolChoice', ($event.target as HTMLSelectElement).value)"
      >
        <option value="auto">
          auto（模型自行决定）
        </option>
        <option value="required">
          required（必须调用工具）
        </option>
        <option value="none">
          none（禁止调用工具）
        </option>
      </select>
      <div class="af-field-head">
        <label class="af-label">记忆会话键模板（可选）</label>
        <RefPicker
          :variables="variables"
          :upstream="upstreamNodes"
          @pick="insertCfgRef('memoryKey', $event)"
        />
      </div>
      <input
        class="af-input mono"
        :value="cfg('memoryKey', '')"
        placeholder="{{ vars.sessionId }}"
        @input="setCfg('memoryKey', ($event.target as HTMLInputElement).value)"
      >
      <label class="af-label">tools（结构化工具列表）</label>
      <div
        v-for="(tool, i) in agentTools"
        :key="i"
        class="af-tool-card"
      >
        <div class="af-tool-card__head">
          <strong>工具 {{ i + 1 }}</strong>
          <div class="af-spacer" />
          <button
            class="af-btn af-btn--sm"
            :title="`删除工具 ${String(tool.name ?? '')}`"
            @click="removeAgentTool(i)"
          >
            删除
          </button>
        </div>
        <label class="af-label">name</label>
        <input
          class="af-input mono"
          :value="tool.name ?? ''"
          placeholder="工具名（字母、数字、下划线）"
          @input="updateAgentTool(i, { name: ($event.target as HTMLInputElement).value })"
        >
        <label class="af-label">description</label>
        <input
          class="af-input"
          :value="tool.description ?? ''"
          placeholder="给模型看的用途说明"
          @input="updateAgentTool(i, { description: ($event.target as HTMLInputElement).value })"
        >
        <label class="af-label">connectorId</label>
        <select
          class="af-select"
          :value="tool.connectorId ?? ''"
          @change="updateAgentTool(i, { connectorId: ($event.target as HTMLSelectElement).value, operation: '' })"
        >
          <option value="">
            请选择连接器
          </option>
          <option
            v-for="c in toolConnectors"
            :key="c.id"
            :value="c.id"
          >
            {{ c.name }}（{{ c.type === 'MCP' ? 'MCP' : 'HTTP' }}）
          </option>
          <option
            v-if="tool.connectorId && !toolConnectors.some((c) => c.id === tool.connectorId)"
            :value="String(tool.connectorId)"
          >
            {{ tool.connectorId }}（不在当前可用列表）
          </option>
        </select>
        <div class="af-field-head">
          <label class="af-label">operation</label>
          <button
            v-if="agentToolConnector(tool)?.type === 'MCP'"
            type="button"
            class="af-btn af-btn--sm"
            :disabled="manifestOf(String(agentToolConnector(tool)?.id ?? '')).loading"
            @click="loadMcpManifest(String(agentToolConnector(tool)?.id ?? ''), { tools: true })"
          >
            拉取工具清单
          </button>
        </div>
        <input
          class="af-input mono"
          :list="`af-agent-tool-ops-${i}`"
          :value="tool.operation ?? ''"
          placeholder="选择或填写操作名 / 工具名"
          @input="updateAgentTool(i, { operation: ($event.target as HTMLInputElement).value })"
        >
        <datalist :id="`af-agent-tool-ops-${i}`">
          <option
            v-for="op in agentToolOperations(tool)"
            :key="op"
            :value="op"
          />
        </datalist>
        <label class="af-label">idempotency</label>
        <select
          class="af-select"
          :value="tool.idempotency ?? 'KEY_BASED'"
          @change="updateAgentTool(i, { idempotency: ($event.target as HTMLSelectElement).value })"
        >
          <option
            v-for="idem in AGENT_TOOL_IDEMPOTENCY"
            :key="idem"
            :value="idem"
          >
            {{ idem }}
          </option>
        </select>
        <label class="af-label">parametersSchema（JSON 对象）</label>
        <textarea
          class="af-textarea mono"
          rows="5"
          spellcheck="false"
          :value="schemaTextOf(tool, i)"
          @input="setAgentToolSchema(i, ($event.target as HTMLTextAreaElement).value)"
        />
        <p
          v-if="agentToolSchemasValidatedMessage(i)"
          class="af-danger"
          style="font-size: 11px; margin: 4px 0 0"
        >
          {{ agentToolSchemasValidatedMessage(i) }}
        </p>
      </div>
      <button
        class="af-btn af-btn--sm"
        @click="addAgentTool"
      >
        + 添加工具
      </button>
      <p
        class="af-faint"
        style="font-size: 11px; line-height: 1.6; margin: 4px 0 0"
      >
        每项含 name / description / connectorId / operation / parametersSchema。模型只看到工具名与参数说明，连接器与操作留在引擎侧按授权解析。
      </p>
    </template>

    <template v-else>
      <p
        class="af-faint"
        style="font-size: 12px"
      >
        start 节点无配置；入参在「变量」面板维护。
      </p>
    </template>

    <label class="af-label">timeoutMs</label>
    <input
      class="af-input mono"
      type="number"
      :value="node.timeoutMs ?? ''"
      placeholder="默认 30000"
      @input="setTimeoutMs(($event.target as HTMLInputElement).value)"
    >

    <div style="margin-top: 20px; display: flex; gap: 8px; flex-wrap: wrap">
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="Boolean(previewBlocked)"
        :title="previewBlocked ?? '跑这个节点和它的上游，直接看真实输出'"
        @click="!previewBlocked && emit('preview')"
      >
        试跑此节点
      </button>
      <button
        class="af-btn af-btn--danger af-btn--sm"
        @click="emit('remove', node.key)"
      >
        删除节点（Del）
      </button>
    </div>
    <p
      v-if="previewBlocked"
      class="af-faint"
      style="font-size: 11px; line-height: 1.6; margin: 6px 0 0"
    >
      试跑不可用：{{ previewBlocked }}
    </p>
  </aside>
</template>

<style scoped>
.af-drawer {
  width: 320px;
  flex: none;
  background: var(--af-panel);
  border-left: 1px solid var(--af-border);
  padding: 14px;
  overflow: auto;
}

.af-drawer__head {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.af-drawer__help {
  margin: 0 0 10px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--af-text-dim);
}

.af-warn-box {
  margin-bottom: 10px;
  padding: 8px 10px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--af-text);
  background: var(--af-tint-primary);
  border: 1px solid var(--af-primary);
  border-radius: var(--af-radius-sm);
}

.af-warn-box__line {
  margin-top: 4px;
}

.af-field-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-top: 2px;
}

.af-field-head .af-label {
  margin-bottom: 4px;
}

.af-mapping-row {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
}

.af-mapping-row__key {
  flex: none;
  max-width: 84px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
}

.af-subgraph-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 6px 8px;
  margin-bottom: 6px;
  background: var(--af-surface);
  border: 1px solid var(--af-border);
  border-radius: var(--af-radius-sm);
}

.af-subgraph-card {
  padding: 8px;
  margin-bottom: 6px;
  background: var(--af-surface);
  border: 1px solid var(--af-border);
  border-radius: var(--af-radius-sm);
}

.af-branch-card__name {
  max-width: 110px;
  padding: 2px 6px;
  font-size: 11px;
}

.af-tool-card {
  padding: 8px;
  margin-bottom: 8px;
  background: var(--af-surface);
  border: 1px solid var(--af-border);
  border-radius: var(--af-radius-sm);
}

.af-tool-card__head {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 4px;
  font-size: 12px;
}

.af-advanced-json summary {
  cursor: pointer;
  font-size: 11px;
  color: var(--af-text-dim);
  margin: 6px 0;
}

.af-btn:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}
</style>

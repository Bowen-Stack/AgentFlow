<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { executionApi, workflowApi } from '@/api'
import { isRealtimeConnectionLimitError, openSse } from '@/api/sse'
import type { SseHttpError, SseSession } from '@/api/sse'
import { useAuthStore } from '@/stores/auth'
import { errorText } from '@/api/errors'
import type { EngineEvent, ExecutionDetail, NodeExecutionDto, NodeIo } from '@/types/api'
import NodeTree from '@/components/execution/NodeTree.vue'
import IoPanel from '@/components/execution/IoPanel.vue'
import TracePanel from '@/components/execution/TracePanel.vue'
import ExecutionGraph from '@/components/execution/ExecutionGraph.vue'
import type { WorkflowDsl } from '@/dsl/types'
import { canEditRole, currentSpaceRole } from '@/utils/roles'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const executionId = route.params.id as string
const role = computed(() => currentSpaceRole())
const canCancel = computed(() => canEditRole(role.value))
const retryBusy = ref(false)
const actionNotice = ref<string | null>(null)
const actionError = ref<string | null>(null)
/** 每用户实时连接数超限：停止自动重连，给出明确提示与手动重试入口。 */
const realtimeBlocked = ref<string | null>(null)

/** 失败执行：可以在相同版本 / 入参下重试，或定位到失败节点调试。 */
const isFailed = computed(() => {
  const status = detail.value?.execution.status
  return status === 'FAILED' || status === 'TIMED_OUT'
})
const failedNode = computed<NodeExecutionDto | null>(() => {
  const list = detail.value?.nodes ?? []
  return (
    list.find((n) => n.status === 'FAILED') ??
    list.find((n) => n.status === 'TIMED_OUT') ??
    list.find((n) => Boolean(n.errorCode)) ??
    null
  )
})

const detail = ref<ExecutionDetail | null>(null)
/** 执行当时冻结的不可变版本 DSL；图视图据此还原节点与连线。 */
const dsl = ref<WorkflowDsl | null>(null)
const dslLoading = ref(false)
const viewMode = ref<'graph' | 'list'>('graph')
const error = ref<string | null>(null)
const selectedKey = ref<string | null>(null)
const io = ref<NodeIo | null>(null)
const selectedNode = computed<NodeExecutionDto | null>(
  () => nodes.value.find((n) => n.nodeKey === selectedKey.value) ?? null,
)
const ioLoading = ref(false)
const liveNote = ref('')
/** 流式输出（OutputDelta 逐 token 打字机）：nodeKey → 已累计的增量文本。 */
const streamText = ref<Record<string, string>>({})
/** 正在流式输出的节点 key（用于高亮「正在生成」）。 */
const streamingNodeKey = ref<string | null>(null)
let sse: SseSession | null = null
let reconnectTimer: ReturnType<typeof setTimeout> | null = null
let disposed = false
/** 视图级 AbortController：卸载时取消所有在途 REST，旧响应不会再写已卸载组件。 */
const requestController = new AbortController()
const signal = requestController.signal
let reconnectDelay = 1000
/**
 * 已处理事件的最大 seq。SSE 本身保序，但断线重连会从 afterSeq 重新回放，
 * 若不去重，历史 NodeStarted 会把已经 SUCCEEDED 的节点刷回 RUNNING（状态倒退闪烁）。
 */
const lastSeq = ref(0)

const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT'])

const nodes = computed<NodeExecutionDto[]>(() => detail.value?.nodes ?? [])

/** 右栏「结果」：终态看最终产出，运行中/失败给对应的说明。 */
const resultText = computed<string>(() => {
  const d = detail.value
  if (!d) return ''
  if (d.execution.errorCode) return `执行失败：${d.execution.errorCode}`
  if (d.result === null || d.result === undefined) return '见节点输出（选择左侧节点）'
  if (typeof d.result === 'string') return d.result
  return JSON.stringify(d.result, null, 2)
})

function statusClass(s: string): string {
  return {
    RUNNING: 'af-status--running',
    FAILED: 'af-status--failed',
    TIMED_OUT: 'af-status--timed_out',
  }[s] ?? ''
}

/**
 * 快照里携带的事件序号（后端若下发 lastEventSeq/eventSeq/lastSeq 则从它开始订阅）；
 * 旧响应没有该字段时从 0 开始，查询到的事件会先应用再推进游标。
 */
function snapshotEventSeq(snapshot: ExecutionDetail): number {
  const record = snapshot as ExecutionDetail & {
    lastEventSeq?: number
    eventSeq?: number
    lastSeq?: number
  }
  const exec = snapshot.execution as ExecutionDetail['execution'] & {
    lastEventSeq?: number
    eventSeq?: number
    lastSeq?: number
  }
  let max = 0
  for (const value of [
    record.lastEventSeq,
    record.eventSeq,
    record.lastSeq,
    exec.lastEventSeq,
    exec.eventSeq,
    exec.lastSeq,
  ]) {
    if (typeof value === 'number' && Number.isFinite(value) && value > max) max = value
  }
  return max
}

async function load(): Promise<void> {
  const snapshot = await executionApi.detail(executionId, signal)
  if (disposed) return
  detail.value = snapshot
  // 快照已包含的事件序号作为起点；重连/刷新时只允许前进，不把游标退回去重放
  lastSeq.value = Math.max(lastSeq.value, snapshotEventSeq(snapshot))
  // 图的 DSL 是附加信息，不能阻塞 SSE 连接：实时态必须按原来的时序建立。
  void loadDsl()
}

/** 必须取执行冻结时的版本，不能用当前草稿，否则图上的节点与执行记录对不上。
 * 取不到时自动回退到节点列表，不让页面留白，也不丢任何执行信息。 */
async function loadDsl(): Promise<void> {
  const exec = detail.value?.execution
  if (!exec) return
  dslLoading.value = true
  try {
    const workflow = await workflowApi.detail(exec.definitionId, signal)
    if (disposed) return
    const version = workflow.versions.find((v) => v.id === exec.versionId)
    dsl.value = version ? (JSON.parse(version.dslJson) as WorkflowDsl) : null
  } catch {
    if (disposed) return
    dsl.value = null
  } finally {
    if (!disposed) dslLoading.value = false
  }
  if (!dsl.value) viewMode.value = 'list'
}

/**
 * 首屏对齐事件游标。
 *
 * REST 快照已经是投影后的最新状态，但 SSE 默认 `afterSeq=0` 会把整条事件流回放一遍：
 * 老的 `ExecutionStarted` 把 SUSPENDED 刷回 RUNNING，不带 attempt 的 `GateSuspended`
 * 又给同一个节点补一条 attempt=0 的重复行。连上之前先问一次当前 lastSeq，SSE 就只收增量。
 * 取不到就退回回放（下面的状态映射仍能兜住），不让实时通道因为这次查询失败而断开。
 */
async function catchUpSeq(): Promise<void> {
  // 分页追平：查到的事件必须先应用（含终态），再推进游标；重复序号由 applyLiveEvent 去重
  for (let pageNo = 0; pageNo < 100 && !disposed; pageNo += 1) {
    let page: Awaited<ReturnType<typeof executionApi.events>>
    try {
      page = await executionApi.events(executionId, lastSeq.value, 500, signal)
    } catch {
      // 追平失败不阻断连接
      return
    }
    if (disposed) return
    const events = page.events ?? []
    const before = lastSeq.value
    for (const e of events) {
      if (disposed) return
      applyLiveEvent(e)
      if (TERMINAL.has(detail.value?.execution.status ?? '')) break
    }
    if (TERMINAL.has(detail.value?.execution.status ?? '')) {
      if (typeof page.lastSeq === 'number') {
        lastSeq.value = Math.max(lastSeq.value, page.lastSeq)
      }
      return
    }
    if (typeof page.lastSeq === 'number') {
      lastSeq.value = Math.max(lastSeq.value, page.lastSeq)
    }
    if (events.length < 500) return
    if (typeof page.lastSeq === 'number' && page.lastSeq <= before && events.length === 0) return
  }
}

async function selectNode(nodeKey: string): Promise<void> {
  selectedKey.value = nodeKey
  ioLoading.value = true
  io.value = null
  try {
    const data = await executionApi.nodeIo(executionId, nodeKey, signal)
    if (disposed) return
    io.value = data
  } catch {
    if (disposed) return
    io.value = null
  } finally {
    if (!disposed) ioLoading.value = false
  }
}

async function cancel(): Promise<void> {
  if (!canCancel.value) {
    error.value = '当前账号没有此操作权限：只读成员不能取消执行'
    return
  }
  await executionApi.cancel(executionId, signal)
  if (disposed) return
  await load()
}

/**
 * 以相同参数重试：版本与入参来自引擎事件流里的 ExecutionCreated
 * （入参在写入事件前已做 PII 脱敏；没有保存入参的旧执行会明确提示）。
 */
async function retry(): Promise<void> {
  if (!canCancel.value) {
    actionError.value = '当前账号没有此操作权限：只读成员不能重试执行'
    return
  }
  const exec = detail.value?.execution
  if (!exec) return
  retryBusy.value = true
  actionError.value = null
  actionNotice.value = null
  try {
    const page = await executionApi.events(executionId, 0, 500, signal)
    if (disposed) return
    const created = (page.events ?? []).find((e) => e.eventType === 'ExecutionCreated')
    const payload = (created?.payload ?? {}) as Record<string, unknown>
    if (!created || !('initialVariables' in payload)) {
      actionError.value = '无法读取原始入参（该执行的事件里没有保存 initialVariables），请在画布中重新运行'
      return
    }
    const variables = (payload.initialVariables as Record<string, unknown> | null) ?? {}
    const rawPolicy = payload.policy as Record<string, unknown> | undefined
    const policy: { tokenBudget?: number; maxSteps?: number; deadlineMs?: number } = {}
    if (rawPolicy) {
      if (typeof rawPolicy.tokenBudget === 'number') policy.tokenBudget = rawPolicy.tokenBudget
      if (typeof rawPolicy.maxSteps === 'number') policy.maxSteps = rawPolicy.maxSteps
      if (typeof rawPolicy.deadlineMs === 'number') policy.deadlineMs = rawPolicy.deadlineMs
    }
    const versionId =
      (typeof payload.versionId === 'string' && payload.versionId) || exec.versionId
    const result = await executionApi.trigger(exec.definitionId, {
      versionId,
      idempotencyKey: crypto.randomUUID(),
      variables,
      ...(Object.keys(policy).length ? { policy } : {}),
    })
    if (disposed) return
    void router.push({ name: 'execution-detail', params: { id: result.executionId } })
  } catch (e) {
    if (disposed) return
    actionError.value = errorText(e)
  } finally {
    retryBusy.value = false
  }
}

/** 从失败的节点开始调试：回到画布定位该节点并打开试跑（不支持的节点会说明原因）。 */
function debugFailedNode(): void {
  if (!canCancel.value) {
    actionError.value = '当前账号没有此操作权限：只读成员不能调试节点'
    return
  }
  const exec = detail.value?.execution
  const node = failedNode.value
  if (!exec || !node) return
  void router.push({
    name: 'editor',
    params: { id: exec.definitionId },
    query: { node: node.nodeKey, preview: '1' },
  })
}

function stopRealtime(note?: string): void {
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  sse?.close()
  sse = null
  if (note !== undefined) liveNote.value = note
}

function applyLiveEvent(e: EngineEvent): boolean {
  if (!detail.value) return false
  if (typeof e.seq === 'number' && e.seq <= lastSeq.value) return false
  const exec = detail.value.execution
  let terminal = false
  switch (e.eventType) {
    case 'ExecutionCreated':
      if (!TERMINAL.has(exec.status)) exec.status = 'PENDING'
      break
    case 'ExecutionStarted':
      // 万一回放了历史事件，也不能把已经挂起的执行标成运行中
      if (exec.status !== 'SUSPENDED' && !TERMINAL.has(exec.status)) exec.status = 'RUNNING'
      break
    case 'GateSuspended':
      if (!TERMINAL.has(exec.status)) exec.status = 'SUSPENDED'
      break
    case 'GateResolved':
      if (!TERMINAL.has(exec.status)) exec.status = 'RUNNING'
      break
    case 'ExecutionCompleted':
      exec.status = 'SUCCEEDED'
      terminal = true
      break
    case 'ExecutionFailed':
      exec.status = 'FAILED'
      terminal = true
      break
    case 'ExecutionCancelled':
      exec.status = 'CANCELLED'
      terminal = true
      break
    case 'ExecutionTimedOut':
      exec.status = 'TIMED_OUT'
      terminal = true
      break
    case 'OutputDelta':
      // 逐 token 增量：按 nodeKey 累加，展示打字机效果。payload.text 为增量片段。
      if (e.nodeKey) {
        const delta = typeof e.payload.text === 'string' ? e.payload.text : ''
        streamText.value = { ...streamText.value, [e.nodeKey]: (streamText.value[e.nodeKey] ?? '') + delta }
        streamingNodeKey.value = e.nodeKey
      }
      break
    case 'CommandCompleted':
      // 完整结果已落库走既有 output 展示；清除该节点的流式增量，避免与最终输出重复。
      if (e.nodeKey && streamText.value[e.nodeKey] !== undefined) {
        const next = { ...streamText.value }
        delete next[e.nodeKey]
        streamText.value = next
        if (streamingNodeKey.value === e.nodeKey) streamingNodeKey.value = null
      }
      break
    default:
      break
  }

  if (!terminal && e.nodeKey) {
    // 节点事件：轻量更新树（attempt 行以 displayOrder 对齐）
    const rows = detail.value.nodes
    // GateSuspended / NodeRetryScheduled 这类事件的 payload 里没有 attempt：按 attempt=0
    // 去找会扑空，进而给同一个节点 push 一条重复行。没有 attempt 就按 nodeKey 找最后一行。
    const hasAttempt = typeof e.payload.attempt === 'number'
    const attempt = Number(e.payload.attempt ?? 0)
    const existing = hasAttempt
      ? rows.find((n) => n.nodeKey === e.nodeKey && n.attempt === attempt)
      : [...rows].reverse().find((n) => n.nodeKey === e.nodeKey)
    const statusByEvent: Record<string, string> = {
      NodeScheduled: 'SCHEDULED',
      NodeStarted: 'RUNNING',
      NodeCompleted: 'SUCCEEDED',
      NodeFailed: 'FAILED',
      NodeSkipped: 'SKIPPED',
      NodeSuspended: 'SUSPENDED',
      GateSuspended: 'SUSPENDED',
    }
    const status = statusByEvent[e.eventType]
    if (status && existing) {
      // 回放的历史事件不能让终态或挂起态倒退；只有裁决续跑后的 NodeStarted 才允许
      // 把 SUSPENDED 推回 RUNNING（此时前面必有 GateResolved 把执行状态改回 RUNNING）。
      const replayDowngrade =
        (TERMINAL.has(existing.status) || existing.status === 'SKIPPED')
        || (existing.status === 'SUSPENDED' && status !== 'SUSPENDED' && exec.status !== 'RUNNING')
      if (!replayDowngrade) existing.status = status
      if (typeof e.payload.tokenUsed === 'number') existing.tokenUsed = e.payload.tokenUsed
      if (typeof e.payload.latencyMs === 'number') existing.latencyMs = e.payload.latencyMs
      if (typeof e.payload.errorCode === 'string') existing.errorCode = e.payload.errorCode
      if (typeof e.payload.message === 'string') existing.errorMessage = e.payload.message
      // 实际下发的模型在 output 里（LLM 节点）；投影落库前也要能显示，否则要刷新才看到
      const output = e.payload.output
      if (output && typeof output === 'object' && typeof (output as { model?: unknown }).model === 'string') {
        existing.model = (output as { model: string }).model
      }
    } else if (status) {
      rows.push({
        seq: e.seq,
        nodeKey: e.nodeKey,
        displayOrder: e.aggregateVersion,
        status,
        attempt,
        outputDigest: null,
        tokenUsed: Number(e.payload.tokenUsed ?? 0),
        latencyMs: null,
        model: null,
        retryCount: 0,
        errorCode: null,
        errorMessage: null,
        startedAt: null,
        finishedAt: null,
      } as NodeExecutionDto)
    }
  }

  // 先应用事件，再推进游标；重复序号已在入口被跳过。
  if (typeof e.seq === 'number') {
    lastSeq.value = Math.max(lastSeq.value, e.seq)
  }
  if (terminal) {
    stopRealtime('执行已结束')
    void load() // 终态：拉全量对齐投影
  }
  return true
}

/** 建立 SSE；断线或服务端正常结束都先拉 REST 追平，再带游标按退避重连（终态/卸载后停止）。 */
function realtimeLimitText(error: SseHttpError): string {
  const match = (error.detail ?? '').match(/max\s*(\d+)/i)
  const limit = match ? `（每用户最多 ${match[1]} 条）` : ''
  return `当前账号同时查看执行详情的实时连接数已达上限${limit}。`
    + '请关闭其他正在查看执行详情的标签页或窗口，然后点击「重新连接」；本页已停止自动重连。'
}

async function retryRealtime(): Promise<void> {
  realtimeBlocked.value = null
  liveNote.value = ''
  reconnectDelay = 1000
  if (disposed || !detail.value) return
  if (TERMINAL.has(detail.value.execution.status)) {
    liveNote.value = '执行已结束'
    return
  }
  await catchUpSeq()
  if (disposed) return
  if (TERMINAL.has(detail.value.execution.status)) {
    liveNote.value = '执行已结束'
    return
  }
  connectSse()
}

function scheduleReconnect(): void {
  if (disposed || realtimeBlocked.value || TERMINAL.has(detail.value?.execution.status ?? '')) {
    if (!disposed && !realtimeBlocked.value && TERMINAL.has(detail.value?.execution.status ?? '')) {
      liveNote.value = '执行已结束'
    }
    return
  }
  if (reconnectTimer !== null) return
  const delay = reconnectDelay
  liveNote.value = `实时通道断开，${delay / 1000}s 后重连`
  // 断线先追平 REST，避免重连间隔内的事件缺口；随后退避重连
  void load().catch(() => {})
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null
    if (disposed) return
    if (TERMINAL.has(detail.value?.execution.status ?? '')) {
      liveNote.value = '执行已结束'
      return
    }
    reconnectDelay = Math.min(reconnectDelay * 2, 15000)
    connectSse()
  }, delay)
}

function connectSse(): void {
  if (disposed || realtimeBlocked.value || TERMINAL.has(detail.value?.execution.status ?? '')) return
  if (sse) {
    sse.close()
    sse = null
  }
  const headers: Record<string, string> = {}
  if (auth.accessToken) headers['Authorization'] = `Bearer ${auth.accessToken}`
  if (auth.currentSpaceId) headers['X-Space-Id'] = auth.currentSpaceId
  // 带上已处理位置：重连只补增量，不必每次回放整条事件流
  const url = `/api/v1/executions/${executionId}/events/stream?afterSeq=${lastSeq.value}`
  sse = openSse(url, { headers }, {
    onFrame: (frame) => {
      if (disposed) return
      // 收到任意帧说明链路已恢复：复位退避，避免网络闪断一次后永远等 15s。
      reconnectDelay = 1000
      if (frame.event === 'engine-event') {
        try {
          applyLiveEvent(JSON.parse(frame.data) as EngineEvent)
        } catch {
          // 忽略坏帧
        }
      }
    },
    onError: (err) => {
      sse?.close()
      sse = null
      if (disposed || TERMINAL.has(detail.value?.execution.status ?? '')) {
        if (!disposed && TERMINAL.has(detail.value?.execution.status ?? '')) {
          liveNote.value = '执行已结束'
        }
        return
      }
      if (isRealtimeConnectionLimitError(err)) {
        realtimeBlocked.value = realtimeLimitText(err)
        stopRealtime('实时连接数已达上限')
        return
      }
      // 连接正常结束与网络错误同一路径：按 lastSeq 追平、退避重连
      scheduleReconnect()
    },
  })
  liveNote.value = '实时推送中'
}

onMounted(async () => {
  try {
    await load()
  } catch (e) {
    if (disposed) return
    error.value = errorText(e)
    return
  }
  if (disposed) return
  if (TERMINAL.has(detail.value?.execution.status ?? '')) {
    liveNote.value = '执行已结束'
    return
  }
  await catchUpSeq()
  if (disposed) return
  if (TERMINAL.has(detail.value?.execution.status ?? '')) {
    liveNote.value = '执行已结束'
    return
  }
  connectSse()
})

onUnmounted(() => {
  disposed = true
  requestController.abort()
  if (reconnectTimer !== null) {
    clearTimeout(reconnectTimer)
    reconnectTimer = null
  }
  sse?.close()
  sse = null
})
</script>

<template>
  <div style="display: flex; flex-direction: column; height: 100%">
    <div class="af-topbar">
      <router-link
        to="/executions"
        class="af-dim"
      >← 执行列表</router-link>
      <span
        v-if="detail"
        class="af-status"
        :class="statusClass(detail.execution.status)"
      >
        {{ detail.execution.status }}
      </span>
      <span class="mono af-dim">{{ executionId.slice(0, 8) }}</span>
      <span
        class="af-faint"
        style="font-size: 11px"
      >{{ liveNote }}</span>
      <div class="af-spacer" />
      <button
        v-if="detail && !TERMINAL.has(detail.execution.status) && canCancel"
        class="af-btn af-btn--sm af-btn--danger"
        :title="!canCancel ? '只读成员不能取消执行' : undefined"
        @click="cancel"
      >
        取消执行
      </button>
    </div>

    <div
      v-if="detail && isFailed"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; display: flex; align-items: center; gap: 8px; flex-wrap: wrap"
    >
      <span class="af-danger">执行未成功</span>
      <span
        v-if="failedNode"
        class="mono af-dim"
        style="font-size: 12px"
      >失败节点 {{ failedNode.nodeKey }}</span>
      <div class="af-spacer" />
      <button
        class="af-btn af-btn--sm af-btn--primary"
        :disabled="retryBusy || !canCancel"
        :title="!canCancel ? '只读成员不能重试执行：需要编辑（EDITOR）或更高权限' : '以相同的版本与入参重新触发一次执行'"
        @click="retry"
      >
        {{ retryBusy ? '重试中…' : '重试' }}
      </button>
      <button
        class="af-btn af-btn--sm"
        :disabled="!canCancel || !failedNode"
        :title="!canCancel
          ? '只读成员不能调试节点：需要编辑（EDITOR）或更高权限'
          : failedNode
            ? `回到画布定位 ${failedNode.nodeKey} 并打开试跑`
            : '执行记录里没有定位到失败节点'"
        @click="debugFailedNode"
      >
        从失败的节点开始调试
      </button>
    </div>

    <div
      v-if="realtimeBlocked"
      class="af-error-box"
      style="margin: 8px 12px 0; display: flex; align-items: center; gap: 10px; flex-wrap: wrap"
      role="alert"
    >
      <span><strong>实时连接数已达上限</strong> · {{ realtimeBlocked }}</span>
      <button
        class="af-btn af-btn--sm"
        @click="retryRealtime"
      >
        重新连接
      </button>
    </div>
    <div
      v-if="actionError"
      class="af-error-box"
      style="margin: 8px 12px 0"
    >
      {{ actionError }}
    </div>
    <div
      v-if="actionNotice"
      class="af-panel"
      style="margin: 8px 12px 0; padding: 8px 12px; border-color: var(--af-accent-border)"
    >
      <span class="af-accent">{{ actionNotice }}</span>
    </div>

    <div
      v-if="error"
      class="af-error-box"
      style="margin: 8px 12px 0"
    >
      {{ error }}
    </div>

    <div
      v-if="detail"
      style="flex: 1; display: grid; min-height: 0;
         grid-template-columns: minmax(0, 1fr) 340px 280px"
    >
      <div
        class="af-panel"
        style="border-radius: 0; border-width: 0 1px 0 0; display: flex; flex-direction: column; min-width: 0"
      >
        <div style="display: flex; align-items: center; gap: 6px; padding: 8px 10px; border-bottom: 1px solid var(--af-border)">
          <button
            class="af-btn af-btn--sm"
            :class="{ 'af-btn--primary': viewMode === 'graph' }"
            @click="viewMode = 'graph'"
          >
            执行图
          </button>
          <button
            class="af-btn af-btn--sm"
            :class="{ 'af-btn--primary': viewMode === 'list' }"
            @click="viewMode = 'list'"
          >
            节点列表
          </button>
          <span
            class="af-faint mono"
            style="margin-left: auto; font-size: 11px"
          >{{ nodes.length }} 个节点</span>
        </div>
        <div style="flex: 1; min-height: 0">
          <ExecutionGraph
            v-if="viewMode === 'graph' && dsl"
            :dsl="dsl"
            :nodes="nodes"
            :selected-key="selectedKey"
            @select="selectNode"
          />
          <div
            v-else-if="viewMode === 'graph' && dslLoading"
            class="af-faint"
            style="padding: 16px; font-size: 12px"
          >
            正在载入该版本的工作流图…
          </div>
          <div
            v-else-if="viewMode === 'graph'"
            class="af-faint"
            style="padding: 16px; font-size: 12px"
          >
            该版本的 DSL 不可用，已切到节点列表；执行记录完整保留。
          </div>
          <NodeTree
            v-else
            :nodes="nodes"
            :selected-key="selectedKey"
            @select="selectNode"
          />
        </div>
      </div>
      <div
        class="af-panel"
        style="border-radius: 0; border-width: 0 1px 0 0"
      >
        <IoPanel
          :io="io"
          :loading="ioLoading"
          :node-key="selectedKey"
          :node="selectedNode"
        />
      </div>
      <div style="overflow: auto">
        <TracePanel
          :execution="detail.execution"
          :langfuse-base-url="detail.langfuseBaseUrl"
        />
        <div
          v-if="Object.keys(streamText).length > 0"
          style="padding: 12px"
        >
          <div
            v-for="(text, key) in streamText"
            :key="key"
            style="margin-bottom: 10px"
          >
            <div class="af-label">
              {{ key }}
              <span
                v-if="streamingNodeKey === key"
                class="af-faint"
                style="font-size: 10px"
              >· 生成中…</span>
            </div>
            <pre
              class="mono"
              style="white-space: pre-wrap; font-size: 11.5px; margin: 0; line-height: 1.5"
            >{{ text }}<span class="af-cursor">▍</span></pre>
          </div>
        </div>
        <div style="padding: 12px">
          <div
            class="af-label"
            style="margin-top: 0"
          >
            结果
          </div>
          <pre
            class="mono af-dim"
            style="white-space: pre-wrap; font-size: 11.5px"
          >{{ resultText }}</pre>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.af-cursor {
  animation: af-blink 1s steps(1) infinite;
  color: var(--af-accent);
}

@keyframes af-blink {
  50% {
    opacity: 0;
  }
}
</style>

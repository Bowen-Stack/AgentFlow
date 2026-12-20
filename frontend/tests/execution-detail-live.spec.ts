import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type * as ApiModule from '@/api'
import type * as SseModule from '@/api/sse'
import type { ExecutionDetail, ExecutionDto, NodeExecutionDto } from '@/types/api'
import ExecutionDetailView from '@/views/ExecutionDetailView.vue'

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  events: vi.fn(),
  nodeIo: vi.fn(),
  handlers: null as null | { onFrame: (f: { event: string; data: string }) => void; onError?: () => void },
  urls: [] as string[],
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    executionApi: {
      ...actual.executionApi,
      detail: mocks.detail,
      events: mocks.events,
      nodeIo: mocks.nodeIo,
      cancel: vi.fn(),
    },
    workflowApi: {
      ...actual.workflowApi,
      // 该用例聚焦 SSE 实时合并：没有版本 DSL 时页面回退到节点列表，断言保持不变。
      detail: vi.fn(async () => ({ definition: {}, versions: [] })),
    },
  }
})

vi.mock('@/api/sse', async (importOriginal) => {
  const actual = await importOriginal<typeof SseModule>()
  return {
    ...actual,
    openSse: vi.fn((url: string, _opts: unknown, h: typeof mocks.handlers) => {
      mocks.handlers = h
      mocks.urls.push(url)
      return { close: vi.fn() }
    }),
  }
})

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'ce79f253-5d00-4ffa-b760-b6065223c685' }, fullPath: '/executions/ce79f253' }),
  useRouter: () => ({ push: vi.fn() }),
}))

function node(status: string): NodeExecutionDto {
  return {
    seq: 25,
    nodeKey: 'review',
    displayOrder: 9,
    status,
    attempt: 1,
    outputDigest: null,
    tokenUsed: 0,
    latencyMs: null,
    retryCount: 0,
    errorCode: null,
    errorMessage: null,
    startedAt: null,
    finishedAt: null,
  }
}

function snapshot(status: ExecutionDto['status'], nodeStatus: string): ExecutionDetail {
  return {
    execution: {
      seq: 1,
      id: 'ce79f253-5d00-4ffa-b760-b6065223c685',
      definitionId: 'wf-demo-triage',
      versionId: 'wfv-demo-triage-1',
      triggeredBy: 'u-admin',
      status,
      traceId: 'affdeb66',
      tokenBudget: 50000,
      maxSteps: 50,
      tokenUsed: 0,
      stepsUsed: 0,
      errorCode: null,
      startedAt: '2026-11-20T03:28:55',
      finishedAt: null,
      createdAt: '2026-11-20T03:28:55',
    },
    nodes: [node(nodeStatus)],
  }
}

function frame(seq: number, eventType: string, payload: Record<string, unknown> = {}) {
  return {
    event: 'engine-event',
    data: JSON.stringify({
      seq,
      eventType,
      nodeKey: 'review',
      payload,
      aggregateVersion: seq,
    }),
  }
}

async function mountView(status: ExecutionDto['status'], nodeStatus: string, lastSeq: number) {
  mocks.detail.mockResolvedValue(snapshot(status, nodeStatus))
  mocks.events.mockResolvedValue({ events: [], lastSeq })
  mocks.nodeIo.mockResolvedValue({ in: null, out: null })
  const wrapper = mount(ExecutionDetailView, {
    global: { plugins: [createPinia()] },
  })
  await flushPromises()
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  mocks.handlers = null
  mocks.urls = []
  vi.clearAllMocks()
})

describe('执行详情的实时事件合并', () => {
  it('首屏按当前游标连 SSE，历史回放不会把 SUSPENDED 刷回 RUNNING 或补重复行', async () => {
    const wrapper = await mountView('SUSPENDED', 'SUSPENDED', 41)
    expect(wrapper.find('.af-topbar .af-status').text()).toBe('SUSPENDED')
    expect(mocks.handlers).not.toBeNull()
    mocks.handlers?.onFrame(frame(1, 'ExecutionStarted'))
    mocks.handlers?.onFrame(frame(40, 'GateSuspended'))
    await flushPromises()
    expect(wrapper.find('.af-topbar .af-status').text()).toBe('SUSPENDED')
    expect(wrapper.findAll('.af-tree__row')).toHaveLength(1)
  })

  it('实时 GateSuspended 把执行与节点都标成挂起，且不带 attempt 也不重复建行', async () => {
    const wrapper = await mountView('RUNNING', 'RUNNING', 38)
    mocks.handlers?.onFrame(frame(39, 'NodeSuspended', { attempt: 1 }))
    mocks.handlers?.onFrame(frame(40, 'GateSuspended'))
    await flushPromises()
    expect(wrapper.find('.af-topbar .af-status').text()).toBe('SUSPENDED')
    expect(wrapper.findAll('.af-tree__row')).toHaveLength(1)
    expect(wrapper.find('.af-tree__row .af-status').text()).toBe('SUSPENDED')
  })

  it('NodeCompleted 带回实际下发模型时，节点树上直接就显示', async () => {
    const wrapper = await mountView('RUNNING', 'RUNNING', 38)

    mocks.handlers?.onFrame(frame(39, 'NodeCompleted', {
      attempt: 1,
      tokenUsed: 120,
      output: { model: 'deepseek-v4-pro', text: 'ok' },
    }))
    await flushPromises()

    // 投影落库有 500ms 的间隔，实时事件里已经带着模型了，不该要用户刷新才看到
    expect(wrapper.find('.af-tree__row').text()).toContain('deepseek-v4-pro')
  })

  it('裁决续跑后节点能从 SUSPENDED 回到 RUNNING', async () => {
    const wrapper = await mountView('SUSPENDED', 'SUSPENDED', 40)
    mocks.handlers?.onFrame(frame(42, 'GateResolved'))
    mocks.handlers?.onFrame(frame(43, 'NodeStarted', { attempt: 1 }))
    await flushPromises()
    expect(wrapper.find('.af-topbar .af-status').text()).toBe('RUNNING')
    expect(wrapper.find('.af-tree__row .af-status').text()).toBe('RUNNING')
  })

  it('追平查询到的事件先应用再推进游标：终态事件不会在快照与订阅之间被丢掉', async () => {
    mocks.detail.mockResolvedValueOnce(snapshot('RUNNING', 'RUNNING'))
    mocks.detail.mockResolvedValue(snapshot('SUCCEEDED', 'SUCCEEDED'))
    mocks.events.mockResolvedValue({
      events: [
        {
          seq: 41,
          executionId: 'ce79f253-5d00-4ffa-b760-b6065223c685',
          eventType: 'ExecutionCompleted',
          nodeKey: null,
          payload: {},
          aggregateVersion: 10,
          createdAt: '2026-11-20T03:29:00',
        },
      ],
      lastSeq: 41,
    })
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await flushPromises()
    expect(wrapper.find('.af-topbar .af-status').text()).toBe('SUCCEEDED')
    // 已经到终态：不再建立 SSE 连接
    expect(mocks.urls).toHaveLength(0)
  })

  it('追平事件会先更新节点与游标，重复序号被去重，后续 SSE 带上推进后的 afterSeq', async () => {
    mocks.detail.mockResolvedValue(snapshot('RUNNING', 'RUNNING'))
    mocks.events.mockResolvedValue({
      events: [
        {
          seq: 40,
          executionId: 'ce79f253-5d00-4ffa-b760-b6065223c685',
          eventType: 'NodeCompleted',
          nodeKey: 'review',
          payload: { attempt: 1, tokenUsed: 7, output: { model: 'deepseek-v4-pro' } },
          aggregateVersion: 9,
          createdAt: '2026-11-20T03:28:59',
        },
        {
          seq: 40,
          executionId: 'ce79f253-5d00-4ffa-b760-b6065223c685',
          eventType: 'NodeStarted',
          nodeKey: 'review',
          payload: { attempt: 1 },
          aggregateVersion: 9,
          createdAt: '2026-11-20T03:28:59',
        },
      ],
      lastSeq: 40,
    })
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await flushPromises()
    expect(mocks.events).toHaveBeenCalledWith(
      'ce79f253-5d00-4ffa-b760-b6065223c685', 0, 500, expect.anything(),
    )
    expect(wrapper.find('.af-tree__row .af-status').text()).toBe('SUCCEEDED')
    expect(wrapper.find('.af-tree__row').text()).toContain('deepseek-v4-pro')
    expect(mocks.urls[0]).toContain('afterSeq=40')
  })

  it('快照带事件序号时从该序号开始订阅', async () => {
    const snap = {
      ...snapshot('RUNNING', 'RUNNING'),
      lastEventSeq: 30,
    }
    mocks.detail.mockResolvedValue(snap)
    mocks.events.mockResolvedValue({ events: [], lastSeq: 30 })
    mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await flushPromises()
    expect(mocks.events).toHaveBeenCalledWith(
      'ce79f253-5d00-4ffa-b760-b6065223c685', 30, 500, expect.anything(),
    )
    expect(mocks.urls[0]).toContain('afterSeq=30')
  })

  it('实时通道断开或正常结束后按退避带上最后序号重连，终态后不再重连', async () => {
    vi.useFakeTimers()
    try {
      const wrapper = await mountView('RUNNING', 'RUNNING', 38)
      expect(mocks.urls).toHaveLength(1)
      mocks.handlers?.onError?.()
      await flushPromises()
      expect(wrapper.text()).toContain('1s 后重连')
      await vi.advanceTimersByTimeAsync(1000)
      await flushPromises()
      expect(mocks.urls).toHaveLength(2)
      expect(mocks.urls[1]).toContain('afterSeq=38')

      // 第二次断线退避翻倍：1s 时还不重连，2s 才重连
      mocks.handlers?.onError?.()
      await flushPromises()
      expect(wrapper.text()).toContain('2s 后重连')
      await vi.advanceTimersByTimeAsync(1000)
      await flushPromises()
      expect(mocks.urls).toHaveLength(2)
      await vi.advanceTimersByTimeAsync(1000)
      await flushPromises()
      expect(mocks.urls).toHaveLength(3)

      // 收到终态事件后停止重连
      mocks.handlers?.onFrame(frame(39, 'ExecutionCompleted'))
      await flushPromises()
      mocks.handlers?.onError?.()
      await vi.advanceTimersByTimeAsync(15000)
      await flushPromises()
      expect(mocks.urls).toHaveLength(3)
      expect(wrapper.find('.af-topbar .af-status').text()).toBe('SUCCEEDED')
    } finally {
      vi.useRealTimers()
    }
  })

  it('OutputDelta 逐 token 累加展示，CommandCompleted 清空避免与最终结果重复', async () => {
    const wrapper = await mountView('RUNNING', 'RUNNING', 38)

    mocks.handlers?.onFrame(frame(39, 'OutputDelta', { text: '事件' }))
    mocks.handlers?.onFrame(frame(40, 'OutputDelta', { text: '溯源' }))
    await flushPromises()

    // 两个增量已累加，打字机区域显示完整片段 + 光标
    const streamBlock = wrapper.findAll('pre.mono').find((p) => p.text().includes('事件溯源'))
    expect(streamBlock).toBeTruthy()
    expect(streamBlock!.text()).toContain('事件溯源')

    // 完整结果落库（CommandCompleted），流式增量被清除，不与最终 output 重复
    mocks.handlers?.onFrame(frame(41, 'CommandCompleted', { tokenUsed: 10 }))
    await flushPromises()
    expect(wrapper.findAll('pre.mono').find((p) => p.text().includes('事件溯源'))).toBeUndefined()
  })
})

import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type * as ApiModule from '@/api'
import type * as SseModule from '@/api/sse'
import { SseHttpError } from '@/api/sse'
import type { ExecutionDetail } from '@/types/api'
import ExecutionDetailView from '@/views/ExecutionDetailView.vue'

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  events: vi.fn(),
  nodeIo: vi.fn(),
  workflowDetail: vi.fn(),
  openSse: vi.fn(),
  handlers: null as null | { onFrame: (f: { event: string; data: string }) => void; onError?: (e: unknown) => void },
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
    workflowApi: { ...actual.workflowApi, detail: mocks.workflowDetail },
  }
})

vi.mock('@/api/sse', async (importOriginal) => {
  const actual = await importOriginal<typeof SseModule>()
  return {
    ...actual,
    openSse: (url: string, opts: unknown, h: typeof mocks.handlers) => {
      mocks.handlers = h
      return mocks.openSse(url, opts, h)
    },
  }
})

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'exec-limit' }, fullPath: '/executions/exec-limit' }),
  useRouter: () => ({ push: vi.fn() }),
}))

function snapshot(): ExecutionDetail {
  return {
    execution: {
      seq: 1, id: 'exec-limit', definitionId: 'wf-1', versionId: 'v-1',
      triggeredBy: 'u1', status: 'RUNNING', traceId: 'tr', tokenBudget: 1000,
      maxSteps: 10, tokenUsed: 0, stepsUsed: 0, errorCode: null,
      startedAt: '2026-12-20T00:00:00Z', finishedAt: null, createdAt: '2026-12-20T00:00:00Z',
    },
    nodes: [],
  }
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.handlers = null
  mocks.detail.mockResolvedValue(snapshot())
  mocks.events.mockResolvedValue({ events: [], lastSeq: 0 })
  mocks.nodeIo.mockResolvedValue({ in: null, out: null })
  mocks.workflowDetail.mockResolvedValue({ versions: [] })
  mocks.openSse.mockReturnValue({ close: vi.fn() })
})

describe('执行详情 SSE 连接数超限', () => {
  it('收到 429 连接超限后停止重连并给出明确提示，可手动重新连接', async () => {
    vi.useFakeTimers()
    try {
      const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
      await flushPromises()
      await flushPromises()
      expect(mocks.openSse).toHaveBeenCalledTimes(1)

      mocks.handlers?.onError?.(
        new SseHttpError(429, 'AGT-RATE-LIMIT-001', 'too many realtime connections for user (max 5)'),
      )
      await flushPromises()
      await vi.advanceTimersByTimeAsync(30_000)
      await flushPromises()

      // 不会一直重连
      expect(mocks.openSse).toHaveBeenCalledTimes(1)
      expect(wrapper.text()).toContain('实时连接数已达上限')
      expect(wrapper.text()).toContain('最多 5 条')
      expect(wrapper.text()).toContain('停止自动重连')
      expect(wrapper.text()).not.toContain('后重连')

      const retry = wrapper.findAll('button').find((b) => b.text() === '重新连接')
      expect(retry).toBeTruthy()
      await retry!.trigger('click')
      await flushPromises()
      expect(mocks.openSse).toHaveBeenCalledTimes(2)
      expect(wrapper.text()).not.toContain('实时连接数已达上限')
    } finally {
      vi.useRealTimers()
    }
  })

  it('普通网络错误仍按退避策略重连', async () => {
    vi.useFakeTimers()
    try {
      const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
      await flushPromises()
      await flushPromises()
      mocks.handlers?.onError?.(new Error('network blip'))
      await flushPromises()
      expect(wrapper.text()).toContain('1s 后重连')
      await vi.advanceTimersByTimeAsync(1000)
      await flushPromises()
      expect(mocks.openSse).toHaveBeenCalledTimes(2)
    } finally {
      vi.useRealTimers()
    }
  })
})

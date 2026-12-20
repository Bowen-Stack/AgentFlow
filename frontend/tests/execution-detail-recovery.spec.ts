import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type * as ApiModule from '@/api'
import type { ExecutionDetail } from '@/types/api'
import ExecutionDetailView from '@/views/ExecutionDetailView.vue'

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  events: vi.fn(),
  nodeIo: vi.fn(),
  trigger: vi.fn(),
  workflowDetail: vi.fn(),
  push: vi.fn(),
  role: null as string | null,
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
      trigger: mocks.trigger,
      cancel: vi.fn(),
    },
    workflowApi: { ...actual.workflowApi, detail: mocks.workflowDetail },
  }
})

vi.mock('@/api/sse', () => ({ openSse: vi.fn(() => ({ close: vi.fn() })) }))

vi.mock('vue-router', () => ({
  useRoute: () => ({ params: { id: 'exec-1' }, fullPath: '/executions/exec-1' }),
  useRouter: () => ({ push: mocks.push }),
}))

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    accessToken: 'tok',
    currentSpaceId: 's1',
    currentSpace: mocks.role ? { tenantId: 's1', role: mocks.role } : undefined,
    user: mocks.role ? { memberships: [{ tenantId: 's1', role: mocks.role }] } : null,
  }),
}))

function snapshot(status: 'FAILED' | 'SUCCEEDED', nodeStatus: string): ExecutionDetail {
  return {
    execution: {
      seq: 1,
      id: 'exec-1',
      definitionId: 'wf-1',
      versionId: 'wfv-1',
      triggeredBy: 'u1',
      status,
      traceId: 'tr-1',
      tokenBudget: 50000,
      maxSteps: 50,
      tokenUsed: 10,
      stepsUsed: 2,
      errorCode: status === 'FAILED' ? 'LLM-NOT-CONFIGURED-001' : null,
      startedAt: '2026-12-20T00:00:00Z',
      finishedAt: '2026-12-20T00:00:02Z',
      createdAt: '2026-12-20T00:00:00Z',
    },
    nodes: [
      {
        seq: 2,
        nodeKey: 'fan#kb#kb_hit',
        displayOrder: 1,
        status: nodeStatus,
        attempt: 1,
        outputDigest: null,
        tokenUsed: 0,
        latencyMs: null,
        retryCount: 0,
        errorCode: status === 'FAILED' ? 'LLM-NOT-CONFIGURED-001' : null,
        errorMessage: null,
        startedAt: null,
        finishedAt: null,
      },
    ],
  }
}

function button(wrapper: ReturnType<typeof mount>, text: string) {
  return wrapper.findAll('button').find((b) => b.text() === text)
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.role = null
  mocks.detail.mockResolvedValue(snapshot('FAILED', 'FAILED'))
  mocks.nodeIo.mockResolvedValue({ in: null, out: null })
  mocks.workflowDetail.mockResolvedValue({ versions: [] })
  mocks.trigger.mockResolvedValue({ executionId: 'exec-2', status: 'PENDING' })
  mocks.events.mockResolvedValue({
    events: [
      {
        seq: 1,
        executionId: 'exec-1',
        eventType: 'ExecutionCreated',
        nodeKey: null,
        payload: {
          versionId: 'wfv-1',
          initialVariables: { question: '退款怎么申请' },
          policy: { tokenBudget: 50000, maxSteps: 50, deadlineMs: 120000 },
        },
        aggregateVersion: 1,
        createdAt: '2026-12-20T00:00:00Z',
      },
    ],
    lastSeq: 1,
  })
})

describe('执行失败后的恢复入口', () => {
  it('失败执行展示重试与从失败节点调试按钮；调试跳回画布并带上节点与预览标记', async () => {
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(wrapper.text()).toContain('失败节点 fan#kb#kb_hit')
    const debug = button(wrapper, '从失败的节点开始调试')
    expect(debug).toBeTruthy()
    await debug!.trigger('click')
    expect(mocks.push).toHaveBeenCalledWith({
      name: 'editor',
      params: { id: 'wf-1' },
      query: { node: 'fan#kb#kb_hit', preview: '1' },
    })
  })

  it('重试用相同版本、入参与策略重新触发一次执行', async () => {
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await button(wrapper, '重试')!.trigger('click')
    await flushPromises()

    expect(mocks.trigger).toHaveBeenCalledWith(
      'wf-1',
      expect.objectContaining({
        versionId: 'wfv-1',
        variables: { question: '退款怎么申请' },
        policy: { tokenBudget: 50000, maxSteps: 50, deadlineMs: 120000 },
        idempotencyKey: expect.any(String),
      }),
    )
    expect(mocks.push).toHaveBeenCalledWith({ name: 'execution-detail', params: { id: 'exec-2' } })
  })

  it('旧执行事件里没有保存入参时不触发重试并提示原因', async () => {
    mocks.events.mockResolvedValue({ events: [], lastSeq: 0 })
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await button(wrapper, '重试')!.trigger('click')
    await flushPromises()
    expect(mocks.trigger).not.toHaveBeenCalled()
    expect(wrapper.text()).toContain('无法读取原始入参')
  })

  it('成功执行不显示失败恢复入口', async () => {
    mocks.detail.mockResolvedValue(snapshot('SUCCEEDED', 'SUCCEEDED'))
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(button(wrapper, '重试')).toBeUndefined()
    expect(button(wrapper, '从失败的节点开始调试')).toBeUndefined()
  })

  it('只读成员看到禁用的重试 / 调试按钮，并说明需要什么权限', async () => {
    mocks.role = 'VIEWER'
    const wrapper = mount(ExecutionDetailView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const retry = button(wrapper, '重试')!
    const debug = button(wrapper, '从失败的节点开始调试')!
    expect(retry.attributes('disabled')).toBeDefined()
    expect(retry.attributes('title')).toContain('只读成员')
    expect(retry.attributes('title')).toContain('编辑')
    expect(debug.attributes('disabled')).toBeDefined()
    expect(debug.attributes('title')).toContain('只读成员')
  })
})
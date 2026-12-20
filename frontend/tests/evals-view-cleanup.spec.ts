import { describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import EvalsView from '@/views/EvalsView.vue'

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  detail: vi.fn(),
  datasets: vi.fn(),
  dataset: vi.fn(),
  run: vi.fn(),
  experiments: vi.fn(),
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    workflowApi: { ...actual.workflowApi, list: mocks.list, detail: mocks.detail },
    evalApi: {
      ...actual.evalApi,
      datasets: mocks.datasets,
      dataset: mocks.dataset,
      run: mocks.run,
      experiments: mocks.experiments,
    },
  }
})

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: { memberships: [{ tenantId: 's1', role: 'EDITOR' }] },
    currentSpaceId: 's1',
  }),
}))

describe('页面离开时清理轮询定时器', () => {
  it('EvalsView 卸载后不再轮询运行中的评测', async () => {
    vi.useFakeTimers()
    try {
      mocks.list.mockResolvedValue({ items: [], nextCursor: null })
      mocks.detail.mockResolvedValue({ versions: [] })
      mocks.experiments.mockResolvedValue([])
      mocks.datasets.mockResolvedValue([{ id: 'ds-1', name: '回归集' }])
      const run = {
        id: 'run-1', datasetId: 'ds-1', definitionId: 'wf-1', versionId: 'v-1',
        status: 'RUNNING', total: 1, passed: 0, failed: 0,
      }
      mocks.dataset.mockResolvedValue({ cases: [], runs: [run] })
      mocks.run.mockResolvedValue({ run, results: [] })

      const wrapper = mount(EvalsView)
      await flushPromises()
      // 点击运行记录行打开详情 → 状态 RUNNING 启动 3s 轮询
      const row = wrapper.findAll('tbody tr').find((tr) => tr.text().includes('RUNNING'))
      expect(row).toBeTruthy()
      await row!.trigger('click')
      await flushPromises()
      const callsAfterOpen = mocks.run.mock.calls.length
      expect(callsAfterOpen).toBeGreaterThan(0)

      await vi.advanceTimersByTimeAsync(3000)
      await flushPromises()
      expect(mocks.run.mock.calls.length).toBe(callsAfterOpen + 1)

      wrapper.unmount()
      const callsAtUnmount = mocks.run.mock.calls.length
      await vi.advanceTimersByTimeAsync(9000)
      await flushPromises()
      expect(mocks.run.mock.calls.length).toBe(callsAtUnmount)
    } finally {
      vi.useRealTimers()
    }
  })
})
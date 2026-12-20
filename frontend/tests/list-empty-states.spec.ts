import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import WorkflowListView from '@/views/WorkflowListView.vue'
import ExecutionListView from '@/views/ExecutionListView.vue'

const mocks = vi.hoisted(() => ({
  workflows: vi.fn(),
  executions: vi.fn(),
  push: vi.fn(),
  role: null as string | null,
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    workflowApi: { ...actual.workflowApi, list: mocks.workflows },
    executionApi: { ...actual.executionApi, list: mocks.executions },
  }
})

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.push }),
}))

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: mocks.role
      ? { memberships: [{ tenantId: 's1', name: 'Space One', type: 'SPACE', role: mocks.role }] }
      : null,
    currentSpaceId: 's1',
  }),
}))

beforeEach(() => {
  vi.clearAllMocks()
  mocks.role = null
  mocks.workflows.mockResolvedValue({ items: [], nextCursor: null })
  mocks.executions.mockResolvedValue({ items: [], nextCursor: null })
})

describe('空状态文案与按钮一致', () => {
  it('工作流列表空状态引用右上角真实按钮文案「＋ 新建工作流」', async () => {
    const wrapper = mount(WorkflowListView)
    await flushPromises()
    expect(wrapper.text()).toContain('还没有工作流，点击右上角「＋ 新建工作流」开始。')
    expect(wrapper.findAll('button').some((b) => b.text() === '＋ 新建工作流')).toBe(true)
  })

  it('工作流列表筛选无结果时给出清空筛选按钮', async () => {
    const wrapper = mount(WorkflowListView)
    await flushPromises()
    await wrapper.find('input[placeholder="搜索名称或描述…"]').setValue('不存在')
    await wrapper.findAll('button').find((b) => b.text() === '查询')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('没有符合当前筛选条件的工作流')
    const clear = wrapper.findAll('button').find((b) => b.text() === '清空筛选')
    expect(clear).toBeTruthy()
    await clear!.trigger('click')
    await flushPromises()
    expect(wrapper.find('input[placeholder="搜索名称或描述…"]').element).toHaveProperty('value', '')
  })

  it('只读成员看到带权限说明的空状态文案', async () => {
    mocks.role = 'VIEWER'
    const wrapper = mount(WorkflowListView)
    await flushPromises()
    expect(wrapper.text()).toContain('还没有工作流；只读成员可以查看，新建需要编辑权限。')
  })

  it('执行列表空状态给出去工作流列表的入口', async () => {
    const wrapper = mount(ExecutionListView, { global: { mocks: { $router: { push: mocks.push } } } })
    await flushPromises()
    expect(wrapper.text()).toContain('还没有执行记录')
    expect(wrapper.text()).toContain('点击「运行」发起第一次执行')
    expect(wrapper.findAll('button').some((b) => b.text() === '去工作流列表')).toBe(true)
  })

  it('执行列表按状态筛选无结果时可一键查看全部执行', async () => {
    const wrapper = mount(ExecutionListView, { global: { mocks: { $router: { push: mocks.push } } } })
    await flushPromises()
    await wrapper.find('select').setValue('FAILED')
    await flushPromises()
    expect(mocks.executions).toHaveBeenLastCalledWith(
      expect.objectContaining({ status: 'FAILED' }),
    )
    expect(wrapper.text()).toContain('当前筛选条件下没有执行记录')
    await wrapper.findAll('button').find((b) => b.text() === '查看全部执行')!.trigger('click')
    await flushPromises()
    expect(mocks.executions).toHaveBeenLastCalledWith(
      expect.objectContaining({ status: undefined }),
    )
  })

  it('指定工作流的执行页空状态提供打开画布入口', async () => {
    const wrapper = mount(ExecutionListView, {
      props: { definitionId: 'wf-1' },
      global: { mocks: { $router: { push: mocks.push } } },
    })
    await flushPromises()
    expect(wrapper.text()).toContain('这条工作流还没有执行记录')
    expect(wrapper.findAll('button').some((b) => b.text() === '打开画布')).toBe(true)
  })
})
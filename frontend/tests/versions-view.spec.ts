import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import VersionsView from '@/views/VersionsView.vue'

const mocks = vi.hoisted(() => ({
  detail: vi.fn(),
  freeze: vi.fn(),
  publish: vi.fn(),
  rollback: vi.fn(),
  role: null as string | null,
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    workflowApi: {
      ...actual.workflowApi,
      detail: mocks.detail,
      freeze: mocks.freeze,
      publish: mocks.publish,
      rollback: mocks.rollback,
    },
  }
})

vi.mock('vue-router', () => ({ useRoute: () => ({ params: { id: 'wf-1' } }) }))

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: mocks.role
      ? { memberships: [{ tenantId: 's1', name: 'Space One', type: 'SPACE', role: mocks.role }] }
      : null,
    currentSpaceId: 's1',
  }),
}))

function detail() {
  return {
    definition: {
      seq: 1, id: 'wf-1', tenantId: 't', name: 'demo', description: null,
      status: 'PUBLISHED', currentVersionId: 'v-1', maxConcurrent: 0,
      draftDsl: null, draftChecksum: null, createdBy: 'u', createdAt: null, updatedAt: null,
    },
    versions: [
      {
        id: 'v-1', definitionId: 'wf-1', versionNo: 1, dslJson: '{}', dslChecksum: 'abc111',
        publishedAt: null, publishedBy: null, createdBy: 'u', createdAt: '2026-01-01T00:00:00Z',
      },
      {
        id: 'v-2', definitionId: 'wf-1', versionNo: 2, dslJson: '{}', dslChecksum: 'abc222',
        publishedAt: null, publishedBy: null, createdBy: 'u', createdAt: '2026-01-02T00:00:00Z',
      },
    ],
  }
}

async function mountView(role: string | null) {
  mocks.role = role
  const wrapper = mount(VersionsView)
  await flushPromises()
  return wrapper
}

function button(wrapper: Awaited<ReturnType<typeof mountView>>, text: string) {
  return wrapper.findAll('button').find((b) => b.text() === text)
}

beforeEach(() => {
  vi.clearAllMocks()
  mocks.detail.mockResolvedValue(detail())
  mocks.freeze.mockResolvedValue({ id: 'v-3', versionNo: 3 })
  mocks.publish.mockResolvedValue({ ok: true })
  mocks.rollback.mockResolvedValue({ ok: true })
})

describe('版本管理页的只读与发布权限', () => {
  it('只读成员看到说明，冻结/发布/回滚按钮均禁用且不调用接口', async () => {
    const wrapper = await mountView('VIEWER')
    expect(wrapper.text()).toContain('只读成员')
    expect(wrapper.text()).toContain('不能冻结、发布或回滚')
    expect(button(wrapper, '冻结当前草稿为新版本')!.attributes('disabled')).toBeDefined()
    const publish = button(wrapper, '发布')!
    const rollback = button(wrapper, '回滚到此')!
    expect(publish.attributes('disabled')).toBeDefined()
    expect(rollback.attributes('disabled')).toBeDefined()
    await publish.trigger('click')
    await flushPromises()
    expect(mocks.publish).not.toHaveBeenCalled()
  })

  it('编辑成员可以冻结，但发布与回滚禁用并提示仅管理员可操作', async () => {
    const wrapper = await mountView('EDITOR')
    expect(wrapper.text()).toContain('发布与回滚仅空间管理员可操作')
    expect(button(wrapper, '冻结当前草稿为新版本')!.attributes('disabled')).toBeUndefined()
    expect(button(wrapper, '发布')!.attributes('disabled')).toBeDefined()
    expect(button(wrapper, '回滚到此')!.attributes('disabled')).toBeDefined()
    await button(wrapper, '冻结当前草稿为新版本')!.trigger('click')
    await flushPromises()
    expect(mocks.freeze).toHaveBeenCalledWith('wf-1')
  })

  it('管理员可以发布与回滚', async () => {
    const wrapper = await mountView('ADMIN')
    const publish = button(wrapper, '发布')!
    expect(publish.attributes('disabled')).toBeUndefined()
    await publish.trigger('click')
    await flushPromises()
    expect(mocks.publish).toHaveBeenCalledWith('wf-1', 'v-2')
  })
})

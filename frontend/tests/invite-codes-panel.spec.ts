import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type * as ApiModule from '@/api'
import { ApiError } from '@/api/http'
import InviteCodesPanel from '@/components/admin/InviteCodesPanel.vue'
import { useAuthStore } from '@/stores/auth'
import type { InviteView } from '@/types/api'

const mocks = vi.hoisted(() => ({
  list: vi.fn(),
  create: vi.fn(),
  revoke: vi.fn(),
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    inviteApi: {
      list: mocks.list,
      create: mocks.create,
      revoke: mocks.revoke,
    },
  }
})

function invite(overrides: Partial<InviteView> = {}): InviteView {
  return {
    id: 'inv-1',
    codeMask: 'AF-ABC1-****-WXYZ',
    spaceId: 's1',
    spaceName: 'Space Alpha',
    role: 'EDITOR',
    maxUses: 3,
    usedCount: 1,
    expiresAt: '2026-12-31T00:00:00Z',
    createdBy: 'u-admin',
    creatorEmail: 'admin@example.com',
    creatorName: 'Admin',
    revoked: false,
    revokedAt: null,
    createdAt: '2026-12-20T00:00:00Z',
    status: 'ACTIVE',
    ...overrides,
  }
}

function mountPanel() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.accessToken = 'tok'
  auth.currentSpaceId = 's1'
  auth.user = {
    userId: 'u-admin',
    email: 'admin@example.com',
    displayName: 'Admin',
    memberships: [
      { tenantId: 's1', name: 'Space Alpha', type: 'SPACE', role: 'ADMIN' },
      { tenantId: 's2', name: 'Space Beta', type: 'SPACE', role: 'OWNER' },
    ],
  }
  return mount(InviteCodesPanel, { global: { plugins: [pinia] } })
}

describe('邀请码管理面板', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    mocks.list.mockResolvedValue([invite()])
    mocks.create.mockResolvedValue({
      id: 'inv-new',
      code: 'AF-NEWCODE-1234567890',
      codeMask: 'AF-NEWC-****-7890',
      spaceId: 's1',
      role: 'EDITOR',
      maxUses: 5,
      expiresAt: '2027-01-01T00:00:00Z',
      createdAt: '2026-12-20T00:00:00Z',
    })
    mocks.revoke.mockResolvedValue(invite({ revoked: true, status: 'REVOKED' }))
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText: vi.fn().mockResolvedValue(undefined) },
      configurable: true,
    })
  })

  it('加载当前空间邀请码并打码展示状态、次数与创建人', async () => {
    const wrapper = mountPanel()
    await flushPromises()

    expect(mocks.list).toHaveBeenCalledWith('s1')
    const text = wrapper.text()
    expect(text).toContain('AF-ABC1-****-WXYZ')
    expect(text).not.toContain('AF-NEWCODE-1234567890')
    expect(text).toContain('有效')
    expect(text).toContain('1 / 3')
    expect(text).toContain('Admin（admin@example.com）')
  })

  it('生成邀请码后显示一次性明文并可复制', async () => {
    const wrapper = mountPanel()
    await flushPromises()

    await wrapper.find('#invite-role').setValue('VIEWER')
    await wrapper.find('#invite-max-uses').setValue('5')
    await wrapper.find('#invite-expires-days').setValue('14')
    await wrapper.findAll('button').find((b) => b.text() === '生成邀请码')!.trigger('click')
    await flushPromises()

    expect(mocks.create).toHaveBeenCalledWith({
      spaceId: 's1',
      role: 'VIEWER',
      maxUses: 5,
      expiresInDays: 14,
    })
    const codeInput = wrapper.find<HTMLInputElement>('input[readonly]')
    expect(codeInput.element.value).toBe('AF-NEWCODE-1234567890')

    await wrapper.findAll('button').find((b) => b.text() === '复制邀请码')!.trigger('click')
    await flushPromises()
    expect(navigator.clipboard.writeText).toHaveBeenCalledWith('AF-NEWCODE-1234567890')
    expect(wrapper.text()).toContain('已复制邀请码')
  })

  it('吊销前确认，确认后调用后端并刷新列表', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true)
    const wrapper = mountPanel()
    await flushPromises()

    await wrapper.findAll('button').find((b) => b.text() === '吊销')!.trigger('click')
    await flushPromises()

    expect(confirm).toHaveBeenCalled()
    expect(mocks.revoke).toHaveBeenCalledWith('inv-1')
    expect(mocks.list).toHaveBeenCalledTimes(2)
    confirm.mockRestore()
  })

  it('取消确认时不吊销', async () => {
    const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false)
    const wrapper = mountPanel()
    await flushPromises()

    await wrapper.findAll('button').find((b) => b.text() === '吊销')!.trigger('click')
    await flushPromises()
    expect(mocks.revoke).not.toHaveBeenCalled()
    confirm.mockRestore()
  })

  it('非法使用次数在本地拦截，不请求后端', async () => {
    const wrapper = mountPanel()
    await flushPromises()
    await wrapper.find('#invite-max-uses').setValue('0')
    await wrapper.findAll('button').find((b) => b.text() === '生成邀请码')!.trigger('click')
    await flushPromises()

    expect(mocks.create).not.toHaveBeenCalled()
    expect(wrapper.find('.af-error-box').text()).toContain('使用次数需为 1 到 1000 之间的整数')
  })

  it('后端错误展示可读文案', async () => {
    mocks.list.mockRejectedValue(new ApiError({
      status: 403,
      title: '权限不足',
      detail: 'platform admin or space admin required',
      code: 'WF-FORBIDDEN-001',
      traceId: 't-1',
    } as never))
    const wrapper = mountPanel()
    await flushPromises()
    expect(wrapper.find('.af-error-box').text()).toContain('当前账号没有此操作权限')
  })
})
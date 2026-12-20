import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import { ApiError } from '@/api/http'
import AccountSettingsDialog from '@/components/account/AccountSettingsDialog.vue'

const mocks = vi.hoisted(() => ({
  exportAccount: vi.fn(),
  deleteAccount: vi.fn(),
  downloadJsonFile: vi.fn(),
  markAccountDeleted: vi.fn(),
  push: vi.fn(),
  user: {
    userId: 'u1',
    email: 'me@example.com',
    displayName: '张三',
    memberships: [],
  },
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    authApi: {
      ...actual.authApi,
      exportAccount: mocks.exportAccount,
      deleteAccount: mocks.deleteAccount,
    },
  }
})

vi.mock('@/utils/download', () => ({ downloadJsonFile: mocks.downloadJsonFile }))

vi.mock('@/stores/auth', () => ({
  useAuthStore: () => ({
    user: mocks.user,
    markAccountDeleted: mocks.markAccountDeleted,
  }),
}))

vi.mock('vue-router', () => ({
  useRouter: () => ({ push: mocks.push }),
}))

function mountDialog() {
  return mount(AccountSettingsDialog)
}

function deleteButton(wrapper: ReturnType<typeof mountDialog>, text: string) {
  return wrapper.findAll('button').find((b) => b.text() === text)
}

async function passAckAndConfirm(wrapper: ReturnType<typeof mountDialog>) {
  await wrapper.find('input[type="checkbox"]').setValue(true)
  await deleteButton(wrapper, '注销账号…')!.trigger('click')
  expect(wrapper.text()).toContain('再次确认：注销账号「me@example.com」？')
  await deleteButton(wrapper, '确认注销账号')!.trigger('click')
  await flushPromises()
}

beforeEach(() => {
  vi.clearAllMocks()
  window.sessionStorage.clear()
})

describe('账户设置：数据导出', () => {
  it('点击导出调用接口并下载 JSON 文件', async () => {
    mocks.exportAccount.mockResolvedValue({
      exportedAt: '2026-12-20T10:00:00Z',
      workflows: [{ id: 'wf-1' }],
    })
    const wrapper = mountDialog()
    expect(wrapper.text()).toContain('me@example.com')
    expect(wrapper.text()).toContain('无法恢复')
    expect(wrapper.text()).toContain('转移给同空间的其他管理员')

    await deleteButton(wrapper, '导出我的数据')!.trigger('click')
    await flushPromises()
    expect(mocks.exportAccount).toHaveBeenCalledTimes(1)
    expect(mocks.downloadJsonFile).toHaveBeenCalledWith(
      'agentflow-account-export-2026-12-20.json',
      expect.objectContaining({ workflows: [{ id: 'wf-1' }] }),
    )
    expect(wrapper.text()).toContain('已生成数据导出文件并开始下载')
  })

  it('导出失败时显示可读错误', async () => {
    mocks.exportAccount.mockRejectedValue(new ApiError({
      status: 500,
      title: 'Internal Server Error',
      detail: 'export failed',
      code: 'COM-INTERNAL-001',
      traceId: 't',
    } as never))
    const wrapper = mountDialog()
    await deleteButton(wrapper, '导出我的数据')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('服务暂时不可用')
    expect(mocks.downloadJsonFile).not.toHaveBeenCalled()
  })
})

describe('账户设置：注销账号', () => {
  it('未勾选确认时不能进入注销确认；需要二次确认才会调用接口', async () => {
    const wrapper = mountDialog()
    const first = deleteButton(wrapper, '注销账号…')!
    expect(first.attributes('disabled')).toBeDefined()

    await wrapper.find('input[type="checkbox"]').setValue(true)
    expect(first.attributes('disabled')).toBeUndefined()
    await first.trigger('click')
    expect(wrapper.text()).toContain('再次确认：注销账号「me@example.com」？')
    // 还在二次确认阶段，尚未调用接口
    expect(mocks.deleteAccount).not.toHaveBeenCalled()

    await deleteButton(wrapper, '返回')!.trigger('click')
    expect(wrapper.text()).not.toContain('再次确认：注销账号')

    mocks.deleteAccount.mockResolvedValue({ deleted: true, resourcesTransferred: 4 })
    await deleteButton(wrapper, '注销账号…')!.trigger('click')
    await deleteButton(wrapper, '确认注销账号')!.trigger('click')
    await flushPromises()

    expect(mocks.deleteAccount).toHaveBeenCalledTimes(1)
    expect(mocks.markAccountDeleted).toHaveBeenCalledTimes(1)
    expect(mocks.push).toHaveBeenCalledWith({ name: 'login' })
    expect(window.sessionStorage.getItem('af.account.deleted')).toContain('已转移 4 项资源')
    expect(wrapper.emitted('close')).toHaveLength(1)
  })

  it('409 为平台唯一管理员时显示具体原因', async () => {
    mocks.deleteAccount.mockRejectedValue(new ApiError({
      status: 409,
      title: '冲突',
      detail: 'cannot delete the only platform administrator; promote another admin first',
      code: 'COM-CONFLICT-001',
      traceId: 't',
    } as never))
    const wrapper = mountDialog()
    await passAckAndConfirm(wrapper)
    expect(wrapper.text()).toContain('平台唯一的管理员')
    expect(wrapper.text()).toContain('promote another admin first')
    expect(mocks.markAccountDeleted).not.toHaveBeenCalled()
    expect(mocks.push).not.toHaveBeenCalled()
  })

  it('409 为空间唯一管理员时带出空间名称', async () => {
    mocks.deleteAccount.mockRejectedValue(new ApiError({
      status: 409,
      title: '冲突',
      detail: "cannot delete account: you are the only administrator of space 'Space Alpha'; transfer ownership or add another admin first",
      code: 'COM-CONFLICT-001',
      traceId: 't',
    } as never))
    const wrapper = mountDialog()
    await passAckAndConfirm(wrapper)
    expect(wrapper.text()).toContain('空间「Space Alpha」唯一的管理员')
  })

  it('409 为空间内仍有资源但没有其他管理员接收时说明资源数量与空间', async () => {
    mocks.deleteAccount.mockRejectedValue(new ApiError({
      status: 409,
      title: '冲突',
      detail: "cannot delete account: you own 3 resource(s) in space 'Team X' which has no other administrator to receive them",
      code: 'COM-CONFLICT-001',
      traceId: 't',
    } as never))
    const wrapper = mountDialog()
    await passAckAndConfirm(wrapper)
    expect(wrapper.text()).toContain('3 项资源')
    expect(wrapper.text()).toContain('Team X')
  })
})
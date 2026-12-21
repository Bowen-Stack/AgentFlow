import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import type { AdminTenantUsage } from '@/api'
import { ApiError } from '@/api/http'
import TenantLimitsDialog from '@/components/admin/TenantLimitsDialog.vue'

const mocks = vi.hoisted(() => ({ updateTenantLimits: vi.fn() }))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    adminApi: { ...actual.adminApi, updateTenantLimits: mocks.updateTenantLimits },
  }
})

function tenant(overrides: Partial<AdminTenantUsage> = {}): AdminTenantUsage {
  return {
    tenantId: 't-space-a',
    name: 'Space Alpha',
    type: 'SPACE',
    parentId: 't-org',
    callsUsed: 100,
    tokensUsed: 1000,
    ownCallLimit: 5000,
    ownTokenLimit: 50000,
    effectiveCallLimit: 1000,
    effectiveTokenLimit: 10000,
    limitedByCall: 't-org',
    limitedByCallName: 'Demo Org',
    limitedByToken: 't-org',
    limitedByTokenName: 'Demo Org',
    inherited: true,
    state: 'ok',
    callUtilization: 0.1,
    tokenUtilization: 0.1,
    ...overrides,
  }
}

beforeEach(() => vi.clearAllMocks())

describe('租户月度限额编辑', () => {
  it('回填租户自己的限额并说明继承与生效规则', () => {
    const wrapper = mount(TenantLimitsDialog, { props: { tenant: tenant() } })
    const inputs = wrapper.findAll('input[type="number"]')
    expect((inputs[0].element as HTMLInputElement).value).toBe('5000')
    expect((inputs[1].element as HTMLInputElement).value).toBe('50000')
    expect(wrapper.text()).toContain('-1 表示该维度不限')
    expect(wrapper.text()).toContain('继承')
    expect(wrapper.text()).toContain('Demo Org')
  })

  it('没有自有上限时回填 -1（不限）', () => {
    const wrapper = mount(TenantLimitsDialog, {
      props: { tenant: tenant({ ownCallLimit: null, ownTokenLimit: null, effectiveCallLimit: null, effectiveTokenLimit: null }) },
    })
    const inputs = wrapper.findAll('input[type="number"]')
    expect((inputs[0].element as HTMLInputElement).value).toBe('-1')
    expect((inputs[1].element as HTMLInputElement).value).toBe('-1')
    expect(wrapper.text()).toContain('不限 calls / 不限 tokens')
  })

  it('校验限额取值（-1 合法，< -1 / 非整数 / 空不合法），不合法时不调用接口', async () => {
    const wrapper = mount(TenantLimitsDialog, { props: { tenant: tenant() } })
    const inputs = wrapper.findAll('input[type="number"]')
    const saveButton = () => wrapper.findAll('button').find((b) => b.text() === '保存限额')!

    await inputs[0].setValue('-2')
    await saveButton().trigger('click')
    expect(wrapper.text()).toContain('不能小于 -1')
    expect(mocks.updateTenantLimits).not.toHaveBeenCalled()

    await inputs[0].setValue('1.5')
    await saveButton().trigger('click')
    expect(wrapper.text()).toContain('必须是整数')
    expect(mocks.updateTenantLimits).not.toHaveBeenCalled()

    await inputs[0].setValue('')
    await saveButton().trigger('click')
    expect(wrapper.text()).toContain('请填写月度调用次数上限')
    expect(mocks.updateTenantLimits).not.toHaveBeenCalled()

    // -1 表示不限，是合法值
    await inputs[0].setValue('-1')
    await inputs[1].setValue('-1')
    await saveButton().trigger('click')
    await flushPromises()
    expect(mocks.updateTenantLimits).toHaveBeenCalledWith('t-space-a', {
      callLimit: -1,
      tokenLimit: -1,
    })
  })

  it('保存成功后调用 PUT 接口并通知父级刷新', async () => {
    mocks.updateTenantLimits.mockResolvedValue({
      tenantId: 't-space-a',
      callLimit: 2000,
      tokenLimit: 0,
      period: '2026-12',
    })
    const wrapper = mount(TenantLimitsDialog, { props: { tenant: tenant() } })
    const inputs = wrapper.findAll('input[type="number"]')
    await inputs[0].setValue('2000')
    await inputs[1].setValue('0')
    await wrapper.findAll('button').find((b) => b.text() === '保存限额')!.trigger('click')
    await flushPromises()
    expect(mocks.updateTenantLimits).toHaveBeenCalledWith('t-space-a', {
      callLimit: 2000,
      tokenLimit: 0,
    })
    expect(wrapper.emitted('saved')).toEqual([['t-space-a']])
  })

  it('保存失败时展示错误与后端说明', async () => {
    mocks.updateTenantLimits.mockRejectedValue(new ApiError({
      status: 404,
      title: 'Not Found',
      detail: 'resource not found',
      code: 'WF-NOT_FOUND-001',
      traceId: 't',
    } as never))
    const wrapper = mount(TenantLimitsDialog, { props: { tenant: tenant() } })
    await wrapper.findAll('button').find((b) => b.text() === '保存限额')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('目标不存在或已被删除')
    expect(wrapper.text()).toContain('后端说明：resource not found')
    expect(wrapper.emitted('saved')).toBeUndefined()
  })
})
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type * as ApiModule from '@/api'
import type { AdminTenantUsage, AdminUsage } from '@/api'
import ExternalCallsPanel from '@/components/admin/ExternalCallsPanel.vue'
import KnowledgeCleanupPanel from '@/components/admin/KnowledgeCleanupPanel.vue'
import RetentionPanel from '@/components/admin/RetentionPanel.vue'
import AdminView from '@/views/AdminView.vue'

const mocks = vi.hoisted(() => ({
  sideEffects: vi.fn(),
  markSideEffectUnknown: vi.fn(),
  deleteSideEffect: vi.fn(),
  knowledgeCleanup: vi.fn(),
  retryKnowledgeCleanup: vi.fn(),
  runRetention: vi.fn(),
  usage: vi.fn(),
  updateTenantLimits: vi.fn(),
  audit: vi.fn(),
  staleExecutions: vi.fn(),
  sweepExecutions: vi.fn(),
}))

vi.mock('@/api', async (importOriginal) => {
  const actual = await importOriginal<typeof ApiModule>()
  return {
    ...actual,
    adminApi: {
      ...actual.adminApi,
      sideEffects: mocks.sideEffects,
      markSideEffectUnknown: mocks.markSideEffectUnknown,
      deleteSideEffect: mocks.deleteSideEffect,
      knowledgeCleanup: mocks.knowledgeCleanup,
      retryKnowledgeCleanup: mocks.retryKnowledgeCleanup,
      runRetention: mocks.runRetention,
      usage: mocks.usage,
      updateTenantLimits: mocks.updateTenantLimits,
      audit: mocks.audit,
      staleExecutions: mocks.staleExecutions,
      sweepExecutions: mocks.sweepExecutions,
    },
  }
})

const SIDE_EFFECTS = [
  {
    idempotencyKey: 'ex-1/tool_1#abc',
    tenantId: 't-space-a',
    connectorId: 'c-pay',
    operation: 'charge',
    status: 'IN_PROGRESS',
    errorCode: null,
    createdAt: '2026-12-20T00:00:00Z',
    updatedAt: '2026-12-20T00:01:00Z',
    leaseExpiresAt: '2026-12-20T00:03:00Z',
  },
  {
    idempotencyKey: 'ex-2/tool_1#def',
    tenantId: 't-space-a',
    connectorId: 'c-msg',
    operation: 'send',
    status: 'UNKNOWN',
    errorCode: 'CONN-TIMEOUT',
    createdAt: '2026-12-20T00:00:00Z',
    updatedAt: '2026-12-20T00:02:00Z',
    leaseExpiresAt: null,
  },
  {
    idempotencyKey: 'ex-3/tool_1#ghi',
    tenantId: 't-space-b',
    connectorId: 'c-msg',
    operation: 'send',
    status: 'COMPLETED',
    errorCode: null,
    createdAt: '2026-12-20T00:00:00Z',
    updatedAt: '2026-12-20T00:03:00Z',
    leaseExpiresAt: null,
  },
]

beforeEach(() => {
  vi.clearAllMocks()
  mocks.sideEffects.mockResolvedValue(SIDE_EFFECTS)
  mocks.markSideEffectUnknown.mockResolvedValue({ idempotencyKey: 'ex-1/tool_1#abc', status: 'UNKNOWN' })
  mocks.deleteSideEffect.mockResolvedValue({ idempotencyKey: 'ex-1/tool_1#abc', deleted: true })
  mocks.knowledgeCleanup.mockResolvedValue([
    {
      id: 'clean-1', tenantId: 't-space-a', kbId: 'kb-1', documentId: 'doc-1', reason: 'DOCUMENT_DELETED',
      status: 'FAILED', attempts: 10, nextAttemptAt: null, lastError: 'engine unreachable',
      createdAt: '2026-12-20T00:00:00Z',
    },
    {
      id: 'clean-2', tenantId: 't-space-a', kbId: 'kb-2', documentId: null, reason: 'KB_DELETED',
      status: 'PENDING', attempts: 2, nextAttemptAt: '2026-12-20T01:00:00Z', lastError: null,
      createdAt: '2026-12-20T00:00:00Z',
    },
  ])
  mocks.retryKnowledgeCleanup.mockResolvedValue({ id: 'clean-1', status: 'PENDING' })
  mocks.runRetention.mockResolvedValue({
    enabled: true,
    executionDays: 90,
    auditDays: 0,
    eventDays: 90,
    nodeIoDays: 90,
    eventsHandledByEngine: true,
    nodesArchived: 12,
    executionsArchived: 3,
    nodesDeleted: 12,
    executionsDeleted: 3,
    auditDeleted: 0,
  })
  vi.spyOn(window, 'confirm').mockReturnValue(true)
  vi.spyOn(window, 'prompt').mockReturnValue('人工核查')
})

describe('管理端：外部调用记录', () => {
  it('只对进行中 / 结果未知的记录提供处置按钮，标记未知调用接口并刷新', async () => {
    const wrapper = mount(ExternalCallsPanel)
    await flushPromises()
    expect(mocks.sideEffects).toHaveBeenCalledWith({ tenantId: undefined, status: undefined, limit: 200 })
    const rows = wrapper.findAll('tbody tr')
    expect(rows).toHaveLength(3)
    expect(rows[0].text()).toContain('进行中')
    expect(rows[1].text()).toContain('结果未知')
    expect(rows[2].text()).toContain('已完成')
    expect(rows[2].text()).toContain('无需处置')

    const mark = rows[0].findAll('button').find((b) => b.text() === '标记为结果未知')
    expect(mark).toBeTruthy()
    await mark!.trigger('click')
    await flushPromises()
    expect(mocks.markSideEffectUnknown).toHaveBeenCalledWith('ex-1/tool_1#abc', '人工核查')
    expect(mocks.sideEffects).toHaveBeenCalledTimes(2)
    expect(wrapper.text()).toContain('已标记为结果未知')
  })

  it('删除记录需要确认；取消确认不调用接口', async () => {
    vi.mocked(window.confirm).mockReturnValueOnce(false)
    const wrapper = mount(ExternalCallsPanel)
    await flushPromises()
    const del = wrapper.findAll('tbody tr')[1].findAll('button').find((b) => b.text() === '删除')
    await del!.trigger('click')
    await flushPromises()
    expect(mocks.deleteSideEffect).not.toHaveBeenCalled()

    vi.mocked(window.confirm).mockReturnValueOnce(true)
    await del!.trigger('click')
    await flushPromises()
    expect(mocks.deleteSideEffect).toHaveBeenCalledWith('ex-2/tool_1#def', '人工核查')
    expect(wrapper.text()).toContain('已删除外部调用记录')
  })

  it('按状态筛选会把条件传给接口', async () => {
    const wrapper = mount(ExternalCallsPanel)
    await flushPromises()
    await wrapper.find('select').setValue('UNKNOWN')
    await flushPromises()
    expect(mocks.sideEffects).toHaveBeenLastCalledWith({
      tenantId: undefined,
      status: 'UNKNOWN',
      limit: 200,
    })
  })
})

describe('管理端：知识库向量清理任务', () => {
  it('展示任务状态，只有失败任务可以重试', async () => {
    const wrapper = mount(KnowledgeCleanupPanel)
    await flushPromises()
    const rows = wrapper.findAll('tbody tr')
    expect(rows).toHaveLength(2)
    expect(rows[0].text()).toContain('失败')
    expect(rows[0].text()).toContain('engine unreachable')
    expect(rows[0].text()).toContain('重试')
    expect(rows[1].text()).toContain('待处理')
    expect(rows[1].findAll('button')).toHaveLength(0)

    await rows[0].findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await flushPromises()
    expect(mocks.retryKnowledgeCleanup).toHaveBeenCalledWith('clean-1')
    expect(wrapper.text()).toContain('已重新入队清理任务')
    expect(mocks.knowledgeCleanup).toHaveBeenCalledTimes(2)
  })
})

describe('管理端：保留期归档', () => {
  it('说明保留期配置位置，手动触发后展示本轮报告', async () => {
    const wrapper = mount(RetentionPanel)
    expect(wrapper.text()).toContain('AF_RETENTION_EXECUTION_DAYS')
    expect(wrapper.text()).toContain('AF_RETENTION_AUDIT_DAYS')
    expect(wrapper.text()).toContain('AF_RETENTION_CRON')
    expect(wrapper.text()).toContain('application.yml')

    await wrapper.findAll('button').find((b) => b.text() === '立即执行一轮归档')!.trigger('click')
    await flushPromises()
    expect(window.confirm).toHaveBeenCalled()
    expect(mocks.runRetention).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('本轮报告')
    expect(wrapper.text()).toContain('本轮归档执行数')
    expect(wrapper.findAll('tbody tr').some((tr) => tr.text().includes('3'))).toBe(true)
  })

  it('取消确认时不触发归档', async () => {
    vi.mocked(window.confirm).mockReturnValueOnce(false)
    const wrapper = mount(RetentionPanel)
    await wrapper.findAll('button').find((b) => b.text() === '立即执行一轮归档')!.trigger('click')
    expect(mocks.runRetention).not.toHaveBeenCalled()
  })
})

describe('管理端：用量页编辑租户限额', () => {
  function tenant(): AdminTenantUsage {
    return {
      tenantId: 't-space-a',
      name: 'Space Alpha',
      type: 'SPACE',
      parentId: 't-org',
      callsUsed: 900,
      tokensUsed: 9500,
      previewTokens: 500,
      ownCallLimit: 9000,
      ownTokenLimit: 90000,
      effectiveCallLimit: 1000,
      effectiveTokenLimit: 10000,
      limitedByCall: 't-org',
      limitedByToken: 't-org',
      inherited: true,
      state: 'near',
      callUtilization: 0.9,
      tokenUtilization: 0.95,
    }
  }

  function usage(): AdminUsage {
    return {
      period: '2026-12',
      from: '2026-12-01',
      tenants: [tenant()],
      totals: {
        tenants: 1, calls: 900, tokens: 9500, previewCalls: 40, previewTokens: 500,
        previewShare: 0.05, executions: 10, executionsFailed: 1, over: 0, near: 1,
      },
      byModel: [],
      cross: { models: [], rows: [], grand: { tokens: 0, calls: 0 } },
    }
  }

  it('从用量表打开编辑弹窗并调用 PUT 更新月度限额', async () => {
    mocks.usage.mockResolvedValue(usage())
    mocks.updateTenantLimits.mockResolvedValue({
      tenantId: 't-space-a', callLimit: 2000, tokenLimit: 20000, period: '2026-12',
    })
    const wrapper = mount(AdminView)
    await flushPromises()
    const edit = wrapper.findAll('button').find((b) => b.text() === '编辑限额')
    expect(edit).toBeTruthy()
    await edit!.trigger('click')
    await flushPromises()
    const dialog = wrapper.find('[aria-label="编辑租户月度限额"]')
    expect(dialog.exists()).toBe(true)
    const inputs = dialog.findAll('input[type="number"]')
    await inputs[0].setValue('2000')
    await inputs[1].setValue('20000')
    await dialog.findAll('button').find((b) => b.text() === '保存限额')!.trigger('click')
    await flushPromises()
    expect(mocks.updateTenantLimits).toHaveBeenCalledWith('t-space-a', {
      callLimit: 2000,
      tokenLimit: 20000,
    })
    expect(wrapper.find('[aria-label="编辑租户月度限额"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('已更新「Space Alpha」的月度限额')
    expect(mocks.usage).toHaveBeenCalledTimes(2)
  })

  it('管理端新增外部调用 / 向量清理 / 保留期标签并切换面板', async () => {
    mocks.usage.mockResolvedValue(usage())
    mocks.audit.mockResolvedValue({ items: [], nextCursor: null })
    const wrapper = mount(AdminView)
    await flushPromises()

    await wrapper.findAll('button').find((b) => b.text() === '外部调用')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('connector_side_effect')
    await wrapper.findAll('button').find((b) => b.text() === '向量清理')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('向量清理任务')
    await wrapper.findAll('button').find((b) => b.text() === '保留期')!.trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('数据保留期与手动归档')
  })
})
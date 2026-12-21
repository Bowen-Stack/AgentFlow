import { beforeEach, describe, expect, it, vi } from 'vitest'

const httpMocks = vi.hoisted(() => ({
  get: vi.fn(),
  post: vi.fn(),
  put: vi.fn(),
  patch: vi.fn(),
  del: vi.fn(),
}))

vi.mock('@/api/http', () => ({
  ...httpMocks,
  ApiError: class ApiError extends Error {},
}))

import { adminApi } from '@/api'

beforeEach(() => {
  vi.clearAllMocks()
  httpMocks.get.mockResolvedValue([])
  httpMocks.post.mockResolvedValue({})
  httpMocks.put.mockResolvedValue({})
})

describe('管理端接口封装', () => {
  it('外部调用记录列表沿用 GET 查询参数', async () => {
    await adminApi.sideEffects({ tenantId: 't-1', status: 'UNKNOWN', limit: 200 })
    expect(httpMocks.get).toHaveBeenCalledWith('/admin/connectors/side-effects', {
      tenantId: 't-1',
      status: 'UNKNOWN',
      limit: 200,
    })
  })

  it('标记结果未知与删除改为 POST 请求体携带 idempotencyKey（不再放进路径）', async () => {
    const key = 'exec-1/tool_1#abc123'
    await adminApi.markSideEffectUnknown(key, '人工核查')
    expect(httpMocks.post).toHaveBeenCalledWith(
      '/admin/connectors/side-effects/mark-unknown',
      { idempotencyKey: key, reason: '人工核查' },
    )
    await adminApi.deleteSideEffect(key, '误操作需重放')
    expect(httpMocks.post).toHaveBeenLastCalledWith(
      '/admin/connectors/side-effects/delete',
      { idempotencyKey: key, reason: '误操作需重放', confirmText: 'DELETE' },
    )
    expect(httpMocks.del).not.toHaveBeenCalled()
  })

  it('租户限额 PUT 与知识库清理 / 保留期接口路径正确', async () => {
    await adminApi.updateTenantLimits('t-space-a', { callLimit: 100, tokenLimit: 2000 })
    expect(httpMocks.put).toHaveBeenCalledWith(
      '/admin/tenants/t-space-a/limits',
      { callLimit: 100, tokenLimit: 2000 },
    )
    await adminApi.knowledgeCleanup({ status: 'FAILED', limit: 50 })
    expect(httpMocks.get).toHaveBeenLastCalledWith('/admin/knowledge/cleanup', {
      status: 'FAILED',
      limit: 50,
    })
    await adminApi.retryKnowledgeCleanup('clean-1')
    expect(httpMocks.post).toHaveBeenCalledWith('/admin/knowledge/cleanup/clean-1/retry', {})
    await adminApi.runRetention()
    expect(httpMocks.post).toHaveBeenLastCalledWith('/admin/retention/run', {})
  })
})

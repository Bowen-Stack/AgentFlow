import { useAuthStore } from '@/stores/auth'

/**
 * 读取当前空间 membership.role（OWNER / ADMIN / EDITOR / VIEWER）。
 *
 * 视图测试有时不会注入 Pinia；此时返回 null，由调用方按「角色未知」保守放行，
 * 真正的权限边界仍由后端逐请求校验。
 */
export function currentSpaceRole(): string | null {
  try {
    const auth = useAuthStore()
    return (
      auth.currentSpace?.role
      ?? auth.user?.memberships.find((m) => m.tenantId === auth.currentSpaceId)?.role
      ?? auth.user?.memberships[0]?.role
      ?? null
    )
  } catch {
    return null
  }
}

/** 只读角色（VIEWER）：不能编辑、冻结、发布、运行或管理触发器。 */
export function isViewerRole(role: string | null): boolean {
  return role === 'VIEWER'
}

/** 编辑及以上（含角色未知时用于兼容既有页面/单测）。 */
export function canEditRole(role: string | null): boolean {
  return !isViewerRole(role)
}

/** 发布/回滚等管理员操作（角色未知时用于兼容既有页面/单测）。 */
export function canAdminRole(role: string | null): boolean {
  return role === null || role === 'OWNER' || role === 'ADMIN'
}

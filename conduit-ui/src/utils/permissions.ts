/**
 * 权限与身份显示：由当前用户算出 isPlatformAdmin（未代入的平台管理员）、isImpersonating（平台管理员代入租户中）、
 * canWrite / canManageUsers（租户管理员，含代入的平台管理员），以及角色、状态与用户名称的中文显示。
 * 前端只用这些结果隐藏入口，真正的权限判断在后端。
 */
import type { AccountStatus, Role, UserView } from '@/api/types'

/** 当前用户的权限 */
export interface Permissions {
  /** 未代入的平台管理员（代入时有效角色是 TENANT_ADMIN，此项为 false） */
  isPlatformAdmin: boolean
  /** 平台管理员正在代入某个租户 */
  isImpersonating: boolean
  /** 可以写租户数据（新建、编辑、删除、导入、启用/禁用、重置密钥） */
  canWrite: boolean
  /** 可以管理本租户的用户 */
  canManageUsers: boolean
}

/** 由当前用户算出权限；未登录时全部为 false */
export function permissionsOf(user: UserView | null): Permissions {
  const role = user?.role
  return {
    isPlatformAdmin: role === 'PLATFORM_ADMIN',
    isImpersonating: Boolean(user?.impersonatedBy),
    canWrite: user?.authorizationEnforced ? Boolean(user.permissions?.some((p) => p.endsWith('.manage'))) : role === 'TENANT_ADMIN',
    canManageUsers: user?.authorizationEnforced ? Boolean(user.tenantPermissions?.includes('member.manage')) : role === 'TENANT_ADMIN',
  }
}

/** 服务端启用细粒度授权时按权限码判断；兼容窗口仍用旧角色。 */
export function hasPermission(user: UserView | null, permission: string, tenant = false): boolean {
  if (!user?.authorizationEnforced) return user?.role === 'TENANT_ADMIN'
  return Boolean((tenant ? user.tenantPermissions : user.permissions)?.includes(permission))
}

/**
 * 能否查看某类数据（如 dashboard.read、asset.read）：细粒度授权下租户级或项目 / 站点级持有即可；兼容窗口（shadow）下租户管理员与只读用户都能看。
 * 平台管理员未代入租户时没有租户数据，不显示。只用于入口显隐，具体对象以行级 permissions 与后端为准。
 */
export function canRead(user: UserView | null, permission: string): boolean {
  if (!user || user.role === 'PLATFORM_ADMIN') return false
  if (!user.authorizationEnforced) return true
  return Boolean(user.permissions?.includes(permission) || user.tenantPermissions?.includes(permission))
}

/**
 * 能否管理某类数据（如 dashboard.manage）：细粒度授权下租户级或项目 / 站点级持有即可（具体对象看行级 permissions），
 * 兼容窗口下为租户管理员（含代入的平台管理员）；未代入的平台管理员为 false。
 */
export function canManage(user: UserView | null, permission: string): boolean {
  if (!user || user.role === 'PLATFORM_ADMIN') return false
  if (!user.authorizationEnforced) return user.role === 'TENANT_ADMIN'
  return Boolean(user.permissions?.includes(permission) || user.tenantPermissions?.includes(permission))
}

/** 能否查看批量任务（batch.read），规则见 canRead */
export function canReadBatch(user: UserView | null): boolean {
  return canRead(user, 'batch.read')
}

/** 能否创建与控制批量任务（batch.manage），规则见 canManage */
export function canManageBatch(user: UserView | null): boolean {
  return canManage(user, 'batch.manage')
}

/** 能否查看告警（alarm.read）：规则同 canReadBatch；兼容窗口下租户管理员与只读用户都能看，未代入的平台管理员不显示 */
export function canReadAlarm(user: UserView | null): boolean {
  if (!user || user.role === 'PLATFORM_ADMIN') return false
  if (!user.authorizationEnforced) return true
  return Boolean(user.permissions?.includes('alarm.read') || user.tenantPermissions?.includes('alarm.read'))
}

/** 能否确认告警（alarm.ack）：细粒度授权下租户级或项目 / 站点级持有即可（具体到某条告警看行上的 canAck），兼容窗口下为租户管理员 */
export function canAckAlarm(user: UserView | null): boolean {
  if (!user || user.role === 'PLATFORM_ADMIN') return false
  if (!user.authorizationEnforced) return user.role === 'TENANT_ADMIN'
  return Boolean(user.permissions?.includes('alarm.ack') || user.tenantPermissions?.includes('alarm.ack'))
}

/** 能否管理告警规则（rule.manage）：细粒度授权下租户级或项目 / 站点级持有即可（具体到某条规则看行上的 permissions），兼容窗口下为租户管理员 */
export function canManageRule(user: UserView | null): boolean {
  if (!user || user.role === 'PLATFORM_ADMIN') return false
  if (!user.authorizationEnforced) return user.role === 'TENANT_ADMIN'
  return Boolean(user.permissions?.includes('rule.manage') || user.tenantPermissions?.includes('rule.manage'))
}

const ROLE_LABELS: Record<Role, string> = {
  PLATFORM_ADMIN: '平台管理员',
  TENANT_ADMIN: '租户管理员',
  TENANT_VIEWER: '只读用户',
}

/** 角色的中文名称 */
export function roleLabel(role: Role): string {
  return ROLE_LABELS[role] ?? role
}

/**
 * 状态的中文名称：ACTIVE 为「启用」；DISABLED 对用户是「禁用」、对租户是「停用」。
 * @param kind 状态的主体，默认用户
 */
export function statusLabel(status: AccountStatus, kind: 'user' | 'tenant' = 'user'): string {
  if (status === 'ACTIVE') {
    return '启用'
  }
  return kind === 'tenant' ? '停用' : '禁用'
}

/** 显示用的名称：有显示名称用显示名称，否则用用户名；没有用户时为空串 */
export function displayNameOf(user: { username: string; displayName: string | null } | null): string {
  return user ? user.displayName || user.username : ''
}

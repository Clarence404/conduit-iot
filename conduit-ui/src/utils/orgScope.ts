/**
 * 组织范围工具（V0.6-A spec 3.2、3.5、5.4）：组织引用 OrgRef 与接口范围参数（projectCode / siteCode / assetCode /
 * includeDescendants）、下拉选项键（"SITE:demo-site-1"）、仪表盘范围请求之间的互转，以及整页共用一次的组织树请求缓存
 * （按会话身份区分：换用户、换租户、进入 / 退出代入后自动重新请求；auth store 在登录、登出、进入 / 退出租户时也显式清除）。
 * 占位项目从不作为范围发出：由选择组件把它设为不可选，这里不做判断。
 */
import { getActivePinia } from 'pinia'
import { organizationApi } from '@/api/organization'
import { useAuthStore } from '@/stores/auth'
import { problemCode } from '@/api/errors'
import { t } from '@/i18n'
import type { OrgNodeType, OrgRef, OrgTreeView } from '@/api/types'
import type { DashboardScopeInput } from '@/api/dashboards'

/** 设备列表、设备统计、告警列表共用的范围参数；三个编码至多一个，includeDescendants 只对资产有意义 */
export interface ScopeParams {
  projectCode?: string
  siteCode?: string
  assetCode?: string
  includeDescendants?: boolean
}

const NODE_TYPES: readonly OrgNodeType[] = ['PROJECT', 'SITE', 'ASSET']

/**
 * 组织引用转接口范围参数。
 * @param ref 组织引用；全租户或 null 不带任何参数（调用者可见的全租户）
 * @param includeDescendants 资产是否含后代资产的设备，缺省 true；项目与站点不带此参数（站点总是含其全部资产）
 */
export function scopeParams(ref: OrgRef | null, includeDescendants = true): ScopeParams {
  if (!ref || ref.type === 'TENANT' || !ref.code) return {}
  switch (ref.type) {
    case 'PROJECT':
      return { projectCode: ref.code }
    case 'SITE':
      return { siteCode: ref.code }
    case 'ASSET':
      return { assetCode: ref.code, includeDescendants }
  }
}

/** 组织引用的字符串键（下拉选项的 value、路由 query）：全租户为 "TENANT"，其余为 "类型:编码" */
export function orgRefKey(ref: OrgRef): string {
  return ref.type === 'TENANT' ? 'TENANT' : `${ref.type}:${ref.code ?? ''}`
}

/** orgRefKey 的逆运算；空串、未知类型或缺编码返回 null。编码中可以含冒号（只按第一个冒号拆分） */
export function parseOrgRefKey(key: string | null | undefined): OrgRef | null {
  if (!key) return null
  if (key === 'TENANT') return { type: 'TENANT' }
  const i = key.indexOf(':')
  if (i <= 0) return null
  const type = key.slice(0, i) as OrgNodeType
  const code = key.slice(i + 1)
  return NODE_TYPES.includes(type) && code ? { type, code } : null
}

/**
 * 组织引用转仪表盘范围请求（spec 5.4）：全租户或 null 显式写 {type:'TENANT'}（修改时范围必填，漏传不会静默变成全租户）。
 * 资产不能作为仪表盘范围，传入资产抛错（由调用方的选择组件限定层级）。
 */
export function dashboardScopeInput(ref: OrgRef | null): DashboardScopeInput {
  if (!ref || ref.type === 'TENANT') return { type: 'TENANT' }
  if (ref.type === 'PROJECT' && ref.code) return { type: 'PROJECT', projectCode: ref.code }
  if (ref.type === 'SITE' && ref.code) return { type: 'SITE', siteCode: ref.code }
  throw new Error(t('org.dashboardScopeInvalid', { type: ref.type }))
}

/** 组织树的加载结果：正常的树，或可见节点过多（400 TREE_TOO_LARGE，界面改为搜索） */
export type OrgTreeLoad = { kind: 'tree'; view: OrgTreeView } | { kind: 'tooLarge' }

/** 模块级缓存：同一页面的多个选择组件与工作台共用一次树请求；key 为请求时的会话身份 */
let cached: { key: string; request: Promise<OrgTreeLoad> } | null = null

/**
 * 当前会话身份：用户名（全平台唯一）+ 租户 + 代入者。UserView 不含用户 id 与租户 id，用等价的唯一键。
 * 自动刷新 token 身份不变，键不变；没有活动的 Pinia（如单元测试）时为空串。
 */
function sessionKey(): string {
  if (!getActivePinia()) return ''
  const user = useAuthStore().user
  return user ? `${user.username}|${user.tenantCode ?? ''}|${user.impersonatedBy ?? ''}` : ''
}

/**
 * 取组织树（同一会话身份有缓存用缓存，身份变化后重新请求）。TREE_TOO_LARGE 作为结果缓存（不重复请求）；
 * 其他错误抛给调用方并清除缓存，下次调用重新请求。
 */
export function loadOrgTree(): Promise<OrgTreeLoad> {
  const key = sessionKey()
  if (cached && cached.key === key) return cached.request
  const entry: { key: string; request: Promise<OrgTreeLoad> } = {
    key,
    request: organizationApi.tree().then(
      (view): OrgTreeLoad => ({ kind: 'tree', view }),
      (error: unknown): OrgTreeLoad => {
        if (problemCode(error) === 'TREE_TOO_LARGE') return { kind: 'tooLarge' }
        // 只清自己这次请求；期间已被 invalidate 并重新发起的不动
        if (cached === entry) cached = null
        throw error
      },
    ),
  }
  cached = entry
  return entry.request
}

/** 清除组织树缓存：会话切换、进入新页面、调整归属或增删组织对象后调用，下次 loadOrgTree 重新请求 */
export function invalidateOrgTree(): void {
  cached = null
}

/**
 * 组织 REST 调用：客户 / 项目 / 站点 / 资产的列表与增删改（V0.3-B1），以及调用者可见的整棵组织树（V0.6-A spec 3.1）。
 * 编码一律经 encodeURIComponent 拼进路径。
 */
import { http } from './client'
import type { AssetView, CustomerView, OrganizationStatus, OrgTreeView, ProjectView, SiteView } from './types'

export interface CustomerInput { code: string; name: string; status: OrganizationStatus }
export interface ProjectInput extends CustomerInput { customerCode: string | null }
export interface SiteInput extends CustomerInput { projectCode: string; timezone: string }
export interface AssetInput extends CustomerInput { siteCode: string; parentCode: string | null; type: string | null }

function resourceApi<T, I>(name: string) {
  const base = `/api/v1/${name}`
  const path = (code: string) => `${base}/${encodeURIComponent(code)}`
  return {
    list: () => http.get<T[]>(base).then((r) => r.data),
    create: (input: I) => http.post<T>(base, input).then((r) => r.data),
    update: (code: string, input: I) => http.put<T>(path(code), input).then((r) => r.data),
    remove: (code: string) => http.delete(path(code)).then(() => undefined),
  }
}

export const customerApi = resourceApi<CustomerView, CustomerInput>('customers')
export const projectApi = resourceApi<ProjectView, ProjectInput>('projects')
export const siteApi = resourceApi<SiteView, SiteInput>('sites')
export const assetApi = resourceApi<AssetView, AssetInput>('assets')

export const organizationApi = {
  /**
   * 调用者可见的组织树（项目 → 站点 → 资产，含占位项目）。可见节点超过上限时 400 TREE_TOO_LARGE，
   * 由调用方按错误码改为搜索模式；页面内共用一次请求见 utils/orgScope.loadOrgTree。
   */
  tree: () => http.get<OrgTreeView>('/api/v1/organization/tree').then((r) => r.data),
}

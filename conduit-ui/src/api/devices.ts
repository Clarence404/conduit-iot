/**
 * 设备相关 REST 调用：分页查询（V0.6-A 起可按项目 / 站点 / 资产范围筛选）、详情、创建、改名/启停、重置密钥、退役（V0.4-B，不可逆）、删除、最新值、
 * 单台与批量调整归属（V0.6-A）。
 * 创建与重置密钥的响应里带有设备密钥明文，服务端只返回这一次，调用方需立即展示给用户。
 * deviceKey 一律经 encodeURIComponent 拼进路径。
 */

import { http } from './client'
import type { DeviceFilterParams } from '@/utils/deviceFilters'
import type { ScopeParams } from '@/utils/orgScope'
import type { AssignBatchRequest, AssignBatchResult, DeviceAssignmentView, DeviceConnection, DeviceCreated, DeviceStatus, DeviceView, LatestView, PageView, SecretView } from './types'

/**
 * 设备列表查询参数：分页 + 筛选（productKey、keyword、online、status、reported、createdFrom 含、createdTo 不含，均为可选）
 * + 组织范围（projectCode / siteCode / assetCode 至多一个，includeDescendants 只对资产有意义；编码不存在或不可见 400 ORGANIZATION_NOT_FOUND）。
 * 服务端无法获取在线状态时（带 online 筛选）返回 503，由调用方走统一错误提示。
 */
export interface DeviceQuery extends DeviceFilterParams, ScopeParams {
  /** 排序（V0.6-A）：缺省按创建倒序；name 按名称升序（名称相同按 deviceKey） */
  sort?: 'name'
  page: number
  size: number
}

const path = (deviceKey: string) => `/api/v1/devices/${encodeURIComponent(deviceKey)}`

export const deviceApi = {
  list: (query: DeviceQuery) =>
    http.get<PageView<DeviceView>>('/api/v1/devices', { params: query }).then((r) => r.data),
  get: (deviceKey: string) => http.get<DeviceView>(path(deviceKey)).then((r) => r.data),
  create: (productKey: string, name: string, siteCode?: string) =>
    http.post<DeviceCreated>('/api/v1/devices', { productKey, name, ...(siteCode ? { siteCode } : {}) }).then((r) => r.data),
  update: (deviceKey: string, name: string, status: DeviceStatus) =>
    http.put<DeviceView>(path(deviceKey), { name, status }).then((r) => r.data),
  resetSecret: (deviceKey: string) =>
    http.post<SecretView>(`${path(deviceKey)}/reset-secret`).then((r) => r.data),
  /** 退役设备（不可逆，需要 device.manage）；已退役 409 DEVICE_RETIRED */
  retire: (deviceKey: string) => http.post<DeviceView>(`${path(deviceKey)}/retire`).then((r) => r.data),
  remove: (deviceKey: string) => http.delete(path(deviceKey)).then(() => undefined),
  latest: (deviceKey: string) => http.get<LatestView>(`${path(deviceKey)}/latest`).then((r) => r.data),
  assignment: (deviceKey: string) =>
    http.get<DeviceAssignmentView>(`${path(deviceKey)}/assignment`).then((r) => r.data),
  assign: (deviceKey: string, siteCode: string, assetCode: string | null) =>
    http.put<DeviceAssignmentView>(`${path(deviceKey)}/assignment`, { siteCode, assetCode }).then((r) => r.data),
  /**
   * 批量调整归属（1～200 台，全有或全无；需要 device.manage）。错误码：400 ASSIGNMENT_INVALID（逐台错误见 errors.assignmentErrors）、
   * ASSET_NOT_IN_SITE、TOO_MANY_DEVICES，404 SITE_NOT_FOUND / ASSET_NOT_FOUND，409 ASSIGNMENT_CONFLICT。
   * 请求体严格读取，assetCode 为空时不发送该字段。
   */
  assignBatch: (b: AssignBatchRequest) =>
    http
      .post<AssignBatchResult>('/api/v1/devices/assignment/batch', {
        deviceKeys: b.deviceKeys,
        siteCode: b.siteCode,
        ...(b.assetCode ? { assetCode: b.assetCode } : {}),
      })
      .then((r) => r.data),
}

/** 设备的 MQTT 连接参数：地址与端口由部署方配置。 */
export async function getConnection(deviceKey: string): Promise<DeviceConnection> {
  return (await http.get<DeviceConnection>(`/api/v1/devices/${encodeURIComponent(deviceKey)}/connection`)).data
}

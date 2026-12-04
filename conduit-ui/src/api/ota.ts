/**
 * OTA 固件升级 REST 调用（V0.4-C）：
 * - 固件包（/api/v1/products/{productKey}/firmware）：分页列表（product.read）、multipart 上传（product.manage，带上传进度）、删除（product.manage）。
 *   错误码：CHECKSUM_MISMATCH、FILE_TOO_LARGE、EMPTY_FILE、INVALID_REQUEST（400），PACKAGE_VERSION_EXISTS、PACKAGE_IN_USE（409）。
 * - 单台升级（/api/v1/devices/{deviceKey}/ota-upgrades）：发起、取消（device.command），分页查询（device.read）。响应里没有令牌。
 *   错误码：PACKAGE_NOT_FOUND（404）、DEVICE_RETIRED、DEVICE_DISABLED、DEVICE_OFFLINE、ALREADY_AT_VERSION、UPGRADE_STATE_CONFLICT（409），
 *   OTA_DISPATCH_FAILED、OTA_NOT_CONFIGURED（503）。
 */

import { http } from './client'
import type { FirmwarePackageView, FirmwareUploadFields, IssueUpgradeRequest, PageView, UpgradeView } from './types'

const packages = (productKey: string) => `/api/v1/products/${encodeURIComponent(productKey)}/firmware`
const upgrades = (deviceKey: string) => `/api/v1/devices/${encodeURIComponent(deviceKey)}/ota-upgrades`

/** 组装上传表单：空白的可选字段不提交（服务端把空白也视为未填，少传更清楚） */
function uploadForm(fields: FirmwareUploadFields, file: File): FormData {
  const data = new FormData()
  data.append('version', fields.version.trim())
  for (const key of ['sha256', 'sign', 'signAlg', 'description'] as const) {
    const value = fields[key].trim()
    if (value) data.append(key, value)
  }
  data.append('file', file)
  return data
}

export const firmwareApi = {
  /** 产品的固件包，按上传时间倒序；page 从 1 开始，size 最大 100 */
  list: (productKey: string, page: number, size: number) =>
    http.get<PageView<FirmwarePackageView>>(packages(productKey), { params: { page, size } }).then((r) => r.data),
  /**
   * 上传固件包，返回包视图。
   * @param onProgress 上传进度回调（0～100 的整数）；浏览器拿不到总长度时不回调
   */
  upload: (productKey: string, fields: FirmwareUploadFields, file: File, onProgress?: (percent: number) => void) =>
    http
      .post<FirmwarePackageView>(packages(productKey), uploadForm(fields, file), {
        onUploadProgress: (e) => {
          if (onProgress && e.total) onProgress(Math.min(100, Math.floor((e.loaded / e.total) * 100)))
        },
      })
      .then((r) => r.data),
  /** 删除固件包；被进行中的升级引用 409 PACKAGE_IN_USE */
  remove: (productKey: string, id: number) => http.delete(`${packages(productKey)}/${id}`).then(() => undefined),
}

export const otaUpgradeApi = {
  /** 发起升级（取代进行中的升级），返回 NOTIFIED 升级 */
  issue: (deviceKey: string, body: IssueUpgradeRequest) => http.post<UpgradeView>(upgrades(deviceKey), body).then((r) => r.data),
  /** 升级记录，按时间倒序；page 从 1 开始 */
  list: (deviceKey: string, page: number, size: number) =>
    http.get<PageView<UpgradeView>>(upgrades(deviceKey), { params: { page, size } }).then((r) => r.data),
  /** 取消进行中的升级（令牌随之失效，不撤回设备上已开始的安装）；已结束 409 UPGRADE_STATE_CONFLICT */
  cancel: (deviceKey: string, id: string) =>
    http.post<UpgradeView>(`${upgrades(deviceKey)}/${encodeURIComponent(id)}/cancel`).then((r) => r.data),
}

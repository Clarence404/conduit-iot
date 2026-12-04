/**
 * 设备 CSV 批量导入 REST 调用（POST /api/v1/device-imports，multipart/form-data，V0.4-B）：预览（dryRun=true）与提交（dryRun=false）。
 * 需要 device.manage。提交成功的响应里有明文密钥，只出现这一次，调用方须立即交给用户下载。
 * 请求级错误码（400）：UNKNOWN_COLUMN、MISSING_COLUMN、TOO_MANY_ROWS、EMPTY_FILE、INVALID_CSV、FILE_TOO_LARGE；
 * 提交时有行错误 400 IMPORT_INVALID（ProblemDetail.errors 为行错误）；并发占用 Key 409 DEVICE_KEY_CONFLICT。
 */

import { http } from './client'
import type { ImportPreview, ImportResult } from './types'

const url = '/api/v1/device-imports'

/** 组装 multipart 表单 */
function form(productKey: string, file: File, dryRun: boolean): FormData {
  const data = new FormData()
  data.append('productKey', productKey)
  data.append('file', file)
  data.append('dryRun', String(dryRun))
  return data
}

export const deviceImportApi = {
  /** 校验并预览，不创建任何设备 */
  preview: (productKey: string, file: File) => http.post<ImportPreview>(url, form(productKey, file, true)).then((r) => r.data),
  /** 整批创建（有任一行错误则整批不创建）；返回带明文密钥的结果 */
  commit: (productKey: string, file: File) => http.post<ImportResult>(url, form(productKey, file, false)).then((r) => r.data),
}

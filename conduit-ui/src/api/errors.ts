/** 把接口错误（Axios 错误、ProblemDetail）转换成可直接展示给用户的中文文案、逐项错误列表与设备导入的行错误。 */

import { isAxiosError } from 'axios'
import type { ImportRowError } from './types'

/** 从接口错误中提取给用户看的文案：优先 ProblemDetail.detail。 */
export function problemMessage(error: unknown): string {
  if (isAxiosError(error)) {
    const detail = (error.response?.data as { detail?: unknown } | undefined)?.detail
    if (typeof detail === 'string' && detail) {
      return detail
    }
    if (error.response) {
      return `请求失败（${error.response.status}）`
    }
    return '无法连接服务器'
  }
  return error instanceof Error ? error.message : '未知错误'
}

/** ProblemDetail 的稳定错误码（code 属性，如 DEVICE_OFFLINE）；没有时返回 null。按码区分处理，不匹配可能变动的中文提示。 */
export function problemCode(error: unknown): string | null {
  if (!isAxiosError(error)) {
    return null
  }
  const code = (error.response?.data as { code?: unknown } | undefined)?.code
  return typeof code === 'string' && code ? code : null
}

/** ProblemDetail.errors 中的一项：identifier 为出错的属性标识（可能没有），message 为错误原因。 */
export interface ProblemFieldError {
  identifier: string | null
  message: string
}

/** ProblemDetail 中的 errors 列表（如物模型导入的逐项错误）；没有时返回空数组。 */
export function problemErrors(error: unknown): ProblemFieldError[] {
  if (!isAxiosError(error)) {
    return []
  }
  const errors = (error.response?.data as { errors?: unknown } | undefined)?.errors
  if (!Array.isArray(errors)) {
    return []
  }
  return errors
    .filter((e): e is { identifier?: unknown; message?: unknown } => typeof e === 'object' && e !== null)
    .map((e) => ({
      identifier: typeof e.identifier === 'string' ? e.identifier : null,
      message: typeof e.message === 'string' ? e.message : '',
    }))
}

/** 从 IMPORT_INVALID 等错误响应中取出行错误（ProblemDetail.errors:[{row, column, message}]）；没有时为空数组 */
export function importRowErrors(error: unknown): ImportRowError[] {
  if (!isAxiosError(error)) return []
  const errors = (error.response?.data as { errors?: unknown } | undefined)?.errors
  if (!Array.isArray(errors)) return []
  return errors
    .filter((e): e is Record<string, unknown> => typeof e === 'object' && e !== null)
    .map((e) => ({
      row: typeof e.row === 'number' ? e.row : 0,
      column: typeof e.column === 'string' ? e.column : '',
      message: typeof e.message === 'string' ? e.message : '',
    }))
}

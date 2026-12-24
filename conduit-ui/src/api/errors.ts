/**
 * 把接口错误（Axios 错误、ProblemDetail）转换成可直接展示给用户的文案、逐项错误列表与设备导入的行错误；
 * 服务端的 detail 已按 Accept-Language 本地化，原样展示；没有 detail 时的兜底文案经词条按当前界面语言取得。
 * 另提供 ProblemDetail 顶层附加属性（如 path、version、updatedByName、errors）的读取，供调用方按 code 分支后取用。
 */

import { isAxiosError } from 'axios'
import type { AssignmentError, ImportRowError } from './types'
import { t } from '@/i18n'

/** 从接口错误中提取给用户看的文案：优先 ProblemDetail.detail（服务端已本地化），否则按状态码、网络错误、未知错误取当前语言的兜底文案。 */
export function problemMessage(error: unknown): string {
  if (isAxiosError(error)) {
    const detail = (error.response?.data as { detail?: unknown } | undefined)?.detail
    if (typeof detail === 'string' && detail) {
      return detail
    }
    if (error.response) {
      return t('errors.requestFailed', { status: error.response.status })
    }
    return t('errors.network')
  }
  return error instanceof Error ? error.message : t('errors.unknown')
}

/** ProblemDetail 的稳定错误码（code 属性，如 DEVICE_OFFLINE）；没有时返回 null。按码区分处理，不匹配会随语言变化的提示文字。 */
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

/**
 * ProblemDetail 响应体：服务端把附加属性（path、version、updatedByName、errors 等）放在顶层。
 * 不是 Axios 错误或没有响应体时返回 null。调用方先按 problemCode 分支，再从这里取附加属性。
 */
export function problemBody(error: unknown): Record<string, unknown> | null {
  if (!isAxiosError(error)) return null
  const data = error.response?.data
  return typeof data === 'object' && data !== null && !Array.isArray(data) ? (data as Record<string, unknown>) : null
}

/** 批量调整归属 400 ASSIGNMENT_INVALID 的逐台错误（errors:[{deviceKey, code}]）；其他错误返回空数组 */
export function assignmentErrors(error: unknown): AssignmentError[] {
  if (problemCode(error) !== 'ASSIGNMENT_INVALID') return []
  const errors = problemBody(error)?.errors
  if (!Array.isArray(errors)) return []
  return errors
    .filter((e): e is Record<string, unknown> => typeof e === 'object' && e !== null)
    .map((e) => ({
      deviceKey: typeof e.deviceKey === 'string' ? e.deviceKey : '',
      code: typeof e.code === 'string' ? e.code : '',
    }))
}

/** 仪表盘版本冲突 409 DASHBOARD_VERSION_CONFLICT 的当前版本与更新人；其他错误返回 null */
export function versionConflict(error: unknown): { version: number | null; updatedByName: string | null } | null {
  if (problemCode(error) !== 'DASHBOARD_VERSION_CONFLICT') return null
  const body = problemBody(error)
  return {
    version: typeof body?.version === 'number' ? body.version : null,
    updatedByName: typeof body?.updatedByName === 'string' ? body.updatedByName : null,
  }
}

/** 错误响应中的 JSON 路径属性 path（如 INVALID_LAYOUT 的 widgets[3].config.properties）；没有时返回 null */
export function problemPath(error: unknown): string | null {
  const path = problemBody(error)?.path
  return typeof path === 'string' && path ? path : null
}

/**
 * API 密钥页的错误文案（V0.7-A spec 11）：按 ProblemDetail 的稳定错误码 code 映射为中文提示，没有码时按网络 / 状态码兜底。
 * 从不展示后端原始 detail（可能是英文或实现细节），未知码同样走兜底。i18n 是后续独立子项目，这里先写死中文。
 * 通用码 UNAUTHENTICATED（401）、FORBIDDEN（403）、NOT_FOUND（404）不单列，按状态码兜底得到同样的中文。
 */
import { isAxiosError } from 'axios'
import { problemCode, problemPath } from '@/api/errors'

/** 填写不合格（INVALID_REQUEST）的通用文案；带 path 时前缀字段中文名 */
const INVALID_REQUEST_TEXT = '填写的内容不符合要求，请检查后重试'

/** 错误码 → 中文文案 */
const CODE_MESSAGES: Record<string, string> = {
  API_KEY_NAME_EXISTS: '已有同名的有效密钥，请换个名称',
  TOO_MANY_API_KEYS: '密钥数量已达上限（每人 10 把、每租户 200 把），请先吊销不用的密钥',
  API_KEY_REVOKED: '该密钥已被吊销',
  API_KEY_NOT_ALLOWED: '平台管理员与代入身份不能创建 API 密钥',
  API_KEY_INVALID: 'API 密钥无效、已吊销或已过期',
  API_KEY_PATH_NOT_ALLOWED: '该接口不对 API 密钥开放',
  API_KEY_READ_ONLY: '只读密钥不能执行写操作',
  API_KEY_AUTH_UNAVAILABLE: '认证服务暂时不可用，请稍后重试',
  RATE_LIMITED: '请求过于频繁，请稍后再试',
  UNKNOWN_FIELD: '请求包含不支持的字段，请刷新页面后重试',
  INVALID_REQUEST: INVALID_REQUEST_TEXT,
}

/** INVALID_REQUEST 的 path（创建请求的字段名）→ 字段中文名 */
const FIELD_LABELS: Record<string, string> = {
  name: '名称',
  access: '访问级别',
  rateLimit: '限流',
  expiresInDays: '有效期',
}

/**
 * 把 API 密钥相关接口的错误转换成给用户看的中文文案。
 * @param error 任意错误（通常是 Axios 错误）
 * @returns 已知码的固定文案；INVALID_REQUEST 带已知 path 时为「字段：…」；否则按无响应 / 5xx / 401 / 403 / 404 / 其他兜底
 */
export function apiKeyErrorMessage(error: unknown): string {
  const code = problemCode(error)
  if (code === 'INVALID_REQUEST') {
    const label = FIELD_LABELS[problemPath(error) ?? '']
    return label ? `${label}：${INVALID_REQUEST_TEXT}` : INVALID_REQUEST_TEXT
  }
  if (code && CODE_MESSAGES[code]) return CODE_MESSAGES[code]
  if (!isAxiosError(error)) return '操作失败，请稍后重试'
  const status = error.response?.status
  if (status === undefined) return '无法连接服务器，请检查网络'
  if (status >= 500) return '服务暂时不可用，请稍后重试'
  if (status === 401) return '登录已过期，请重新登录'
  if (status === 403) return '没有权限执行此操作'
  if (status === 404) return '密钥不存在或已被删除'
  return '操作失败，请稍后重试'
}

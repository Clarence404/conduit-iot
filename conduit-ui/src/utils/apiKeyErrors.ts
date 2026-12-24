/**
 * API 密钥页的错误文案（V0.7-A spec 11、国际化 A）：有稳定错误码 code 时直接显示后端 detail（已按界面语言本地化），
 * 本模块只补上下文额外文字（INVALID_REQUEST 带已知 path、且 detail 未含该字段名时前缀字段名）；没有码或没有 detail 时按网络 / 状态码给当前语言的兜底文案，
 * 不展示无码响应里的原始 detail（可能是实现细节）。
 */
import { isAxiosError } from 'axios'
import { problemBody, problemCode, problemPath } from '@/api/errors'
import { t } from '@/i18n'

/** INVALID_REQUEST 的 path（创建请求的字段名）中有字段名称可前缀的那些 */
const FIELDS: readonly string[] = ['name', 'access', 'rateLimit', 'expiresInDays']

/**
 * 把 API 密钥相关接口的错误转换成给用户看的文案。
 * @param error 任意错误（通常是 Axios 错误）
 * @returns 带错误码时为后端 detail（INVALID_REQUEST 带已知 path 且 detail 里没有该字段名称时为「字段：detail」，字段名按当前语言、不区分大小写比较）；否则按无响应 / 5xx / 401 / 403 / 404 / 其他兜底
 */
export function apiKeyErrorMessage(error: unknown): string {
  const code = problemCode(error)
  const detail = problemBody(error)?.detail
  if (code && typeof detail === 'string' && detail) {
    const path = code === 'INVALID_REQUEST' ? problemPath(error) : null
    if (!path || !FIELDS.includes(path)) return detail
    const label = t(`apiKey.field.${path}`)
    // 后端 detail 已点名字段（如「密钥名称须为 1～64 个字符」）时再加前缀就重复了
    return detail.toLowerCase().includes(label.toLowerCase()) ? detail : t('apiKey.error.field', { label, detail })
  }
  if (!isAxiosError(error)) return t('apiKey.error.failed')
  const status = error.response?.status
  if (status === undefined) return t('apiKey.error.network')
  if (status >= 500) return t('apiKey.error.unavailable')
  if (status === 401) return t('apiKey.error.unauthenticated')
  if (status === 403) return t('apiKey.error.forbidden')
  if (status === 404) return t('apiKey.error.notFound')
  return t('apiKey.error.failed')
}

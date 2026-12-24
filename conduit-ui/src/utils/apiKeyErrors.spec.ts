/**
 * apiKeyErrorMessage 单元测试（V0.7-A spec 11、国际化 A）：有错误码时显示后端 detail、INVALID_REQUEST 带 path 时前缀字段名、
 * 无码时按网络 / 状态码兜底（按当前语言），不返回无码响应的 detail。
 */
import { describe, expect, it } from 'vitest'
import { AxiosError, type AxiosResponse } from 'axios'
import { apiKeyErrorMessage } from './apiKeyErrors'
import { setLocale } from '@/i18n'

function axiosError(response?: Partial<AxiosResponse>) {
  const error = new AxiosError('boom')
  if (response) error.response = response as AxiosResponse
  return error
}

function coded(status: number, code: string, extra: Record<string, unknown> = {}) {
  return axiosError({ status, data: { code, detail: 'raw english', ...extra } })
}

describe('apiKeyErrorMessage', () => {
  it.each([
    [409, 'API_KEY_NAME_EXISTS'],
    [429, 'RATE_LIMITED'],
    [503, 'API_KEY_AUTH_UNAVAILABLE'],
    [404, 'NOT_FOUND'],
    [409, 'SOMETHING_NEW'],
  ])('shows the backend detail for %s %s', (status, code) => {
    expect(apiKeyErrorMessage(coded(status, code, { detail: '后端文案' }))).toBe('后端文案')
  })

  it('prefixes INVALID_REQUEST with the field name from path', () => {
    const error = (path: string) => apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path, detail: '不合法' }))
    expect(error('rateLimit')).toBe('限流：不合法')
    expect(error('name')).toBe('名称：不合法')
    expect(error('access')).toBe('访问级别：不合法')
    expect(error('expiresInDays')).toBe('有效期：不合法')
    expect(error('other')).toBe('不合法')
  })

  it('does not prefix when the backend detail already names the field', () => {
    const error = (path: string, detail: string) => apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path, detail }))
    expect(error('name', '密钥名称须为 1～64 个字符')).toBe('密钥名称须为 1～64 个字符')
    expect(error('access', '访问级别只能是 FULL 或 READ_ONLY')).toBe('访问级别只能是 FULL 或 READ_ONLY')
    expect(error('expiresInDays', '有效期只能是 30、90、365、730 天或不过期')).toBe('有效期只能是 30、90、365、730 天或不过期')
    expect(error('rateLimit', '每秒请求数须为 1～100')).toBe('限流：每秒请求数须为 1～100')
    setLocale('en', { persist: false })
    expect(error('name', 'API key name must be 1-64 characters')).toBe('API key name must be 1-64 characters')
    expect(error('access', 'Access level must be FULL or READ_ONLY')).toBe('Access level must be FULL or READ_ONLY')
    expect(error('expiresInDays', 'Expiry must be 30, 90, 365 or 730 days, or never')).toBe('Expiry must be 30, 90, 365 or 730 days, or never')
    expect(error('rateLimit', 'Requests per second must be 1-100')).toBe('Rate limit: Requests per second must be 1-100')
    setLocale('zh-CN', { persist: false })
  })

  it('falls back by network and status when there is no code', () => {
    expect(apiKeyErrorMessage(axiosError())).toBe('无法连接服务器，请检查网络')
    expect(apiKeyErrorMessage(axiosError({ status: 500, data: { detail: 'raw english' } }))).toBe('服务暂时不可用，请稍后重试')
    expect(apiKeyErrorMessage(axiosError({ status: 503, data: null }))).toBe('服务暂时不可用，请稍后重试')
    expect(apiKeyErrorMessage(axiosError({ status: 403, data: { detail: 'raw english' } }))).toBe('没有权限执行此操作')
    expect(apiKeyErrorMessage(axiosError({ status: 404, data: { detail: 'raw english' } }))).toBe('密钥不存在或已被删除')
    expect(apiKeyErrorMessage(axiosError({ status: 400, data: { detail: 'raw english' } }))).toBe('操作失败，请稍后重试')
    expect(apiKeyErrorMessage(new Error('raw english'))).toBe('操作失败，请稍后重试')
    expect(apiKeyErrorMessage('weird')).toBe('操作失败，请稍后重试')
  })

  it('falls back by status when a coded response has no detail', () => {
    expect(apiKeyErrorMessage(axiosError({ status: 401, data: { code: 'UNAUTHENTICATED' } }))).toBe('登录已过期，请重新登录')
  })

  it('prefixes the field name and localizes fallbacks in English', () => {
    setLocale('en', { persist: false })
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'rateLimit', detail: 'too large' }))).toBe('Rate limit: too large')
    expect(apiKeyErrorMessage(axiosError())).toBe('Cannot connect to the server; check your network')
    expect(apiKeyErrorMessage(axiosError({ status: 404, data: {} }))).toBe('The key does not exist or has been deleted')
  })
})

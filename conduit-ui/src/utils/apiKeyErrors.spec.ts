/**
 * apiKeyErrorMessage 单元测试（V0.7-A spec 11）：每个错误码的中文文案、INVALID_REQUEST 带 path 时前缀字段中文名、
 * 无码时按网络 / 状态码兜底，从不返回后端原始 detail。
 */
import { describe, expect, it } from 'vitest'
import { AxiosError, type AxiosResponse } from 'axios'
import { apiKeyErrorMessage } from './apiKeyErrors'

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
    [409, 'API_KEY_NAME_EXISTS', '已有同名的有效密钥，请换个名称'],
    [409, 'TOO_MANY_API_KEYS', '密钥数量已达上限（每人 10 把、每租户 200 把），请先吊销不用的密钥'],
    [409, 'API_KEY_REVOKED', '该密钥已被吊销'],
    [403, 'API_KEY_NOT_ALLOWED', '平台管理员与代入身份不能创建 API 密钥'],
    [401, 'API_KEY_INVALID', 'API 密钥无效、已吊销或已过期'],
    [403, 'API_KEY_PATH_NOT_ALLOWED', '该接口不对 API 密钥开放'],
    [403, 'API_KEY_READ_ONLY', '只读密钥不能执行写操作'],
    [429, 'RATE_LIMITED', '请求过于频繁，请稍后再试'],
    [503, 'API_KEY_AUTH_UNAVAILABLE', '认证服务暂时不可用，请稍后重试'],
    [400, 'UNKNOWN_FIELD', '请求包含不支持的字段，请刷新页面后重试'],
    [400, 'INVALID_REQUEST', '填写的内容不符合要求，请检查后重试'],
  ])('maps %s %s', (status, code, message) => {
    expect(apiKeyErrorMessage(coded(status, code))).toBe(message)
  })

  it('prefixes INVALID_REQUEST with the field name from path', () => {
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'rateLimit' }))).toBe('限流：填写的内容不符合要求，请检查后重试')
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'name' }))).toBe('名称：填写的内容不符合要求，请检查后重试')
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'access' }))).toBe('访问级别：填写的内容不符合要求，请检查后重试')
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'expiresInDays' }))).toBe('有效期：填写的内容不符合要求，请检查后重试')
    expect(apiKeyErrorMessage(coded(400, 'INVALID_REQUEST', { path: 'other' }))).toBe('填写的内容不符合要求，请检查后重试')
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

  it('maps the generic codes UNAUTHENTICATED / FORBIDDEN / NOT_FOUND to the status fallbacks', () => {
    expect(apiKeyErrorMessage(coded(401, 'UNAUTHENTICATED'))).toBe('登录已过期，请重新登录')
    expect(apiKeyErrorMessage(coded(403, 'FORBIDDEN'))).toBe('没有权限执行此操作')
    expect(apiKeyErrorMessage(coded(404, 'NOT_FOUND'))).toBe('密钥不存在或已被删除')
    for (const code of ['UNAUTHENTICATED', 'FORBIDDEN', 'NOT_FOUND']) {
      expect(apiKeyErrorMessage(coded(403, code))).not.toContain(code)
    }
  })

  it('never shows the backend detail for unknown codes', () => {
    const message = apiKeyErrorMessage(coded(409, 'SOMETHING_NEW'))
    expect(message).not.toContain('raw english')
    expect(message).toBe('操作失败，请稍后重试')
    expect(apiKeyErrorMessage(coded(500, 'SOMETHING_NEW'))).toBe('服务暂时不可用，请稍后重试')
  })
})

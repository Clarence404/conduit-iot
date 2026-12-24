/** withLoginToken 单元测试：请求没有 Authorization（大小写不敏感）时补当前登录令牌；已有（如 Authorize 里填的 cdk_ 密钥）时不覆盖；没有令牌时不加头 */
import { describe, expect, it } from 'vitest'
import { withLoginToken } from './swaggerAuth'

describe('withLoginToken', () => {
  it('addsTokenWhenMissing', () => {
    const intercept = withLoginToken(() => 'jwt-1')
    const req = intercept({ headers: { Accept: 'application/json' } })
    expect(req.headers.Authorization).toBe('Bearer jwt-1')
    expect(req.headers.Accept).toBe('application/json')
  })

  it('interceptorKeepsExistingAuthorization', () => {
    const intercept = withLoginToken(() => 'jwt-1')
    expect(intercept({ headers: { Authorization: 'Bearer cdk_abc' } }).headers).toEqual({ Authorization: 'Bearer cdk_abc' })
    expect(intercept({ headers: { authorization: 'Bearer cdk_abc' } }).headers).toEqual({ authorization: 'Bearer cdk_abc' })
  })

  it('noTokenNoHeader', () => {
    const intercept = withLoginToken(() => null)
    expect(intercept({ headers: {} }).headers).toEqual({})
  })

  it('reads the token at request time, not when created', () => {
    let token: string | null = 'old'
    const intercept = withLoginToken(() => token)
    token = 'new'
    expect(intercept({ headers: {} }).headers.Authorization).toBe('Bearer new')
  })

  it('tolerates a request without headers', () => {
    const intercept = withLoginToken(() => 'jwt-1')
    const req = intercept({} as { headers: Record<string, string> })
    expect(req.headers.Authorization).toBe('Bearer jwt-1')
  })

  it('addsAcceptLanguageAndTokenBothHeaders', () => {
    let locale = 'en'
    const intercept = withLoginToken(() => 'jwt-1', () => locale)
    expect(intercept({ headers: {} }).headers).toEqual({ Authorization: 'Bearer jwt-1', 'Accept-Language': 'en' })
    locale = 'zh-CN'
    expect(intercept({ headers: {} }).headers['Accept-Language']).toBe('zh-CN')
  })

  it('keepsExistingAcceptLanguage', () => {
    const intercept = withLoginToken(() => 'jwt-1', () => 'en')
    const req = intercept({ headers: { 'accept-language': 'zh-CN', Authorization: 'Bearer cdk_x' } })
    expect(req.headers).toEqual({ 'accept-language': 'zh-CN', Authorization: 'Bearer cdk_x' })
  })
})

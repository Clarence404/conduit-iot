/**
 * 「接口文档」页在线试调的认证补头（V0.7-A 补充）：swagger-ui 的请求经浏览器 fetch 发出、不经 axios 拦截器，
 * 由这里给它的 requestInterceptor 补上当前登录令牌，使试调与界面同一身份。
 * 用户在 swagger-ui「Authorize」里填了 cdk_… 密钥时 swagger-ui 已自己加了 Authorization，这里不覆盖（便于验证密钥权限）。
 * 令牌每次请求时现取、只在内存中使用，不做任何持久化。
 * 同时补 Accept-Language（当前界面语言，国际化 A）：试调返回的错误 detail 与界面同一语言；请求已带该头时不覆盖。
 */

/** swagger-ui 交给 requestInterceptor 的请求对象中本模块关心的部分 */
export interface SwaggerRequest {
  headers: Record<string, string>
}

/**
 * 生成 swagger-ui 的 requestInterceptor。
 * @param getToken 取当前登录令牌（每次请求时调用；与 api/client.ts 相同，读 auth store 的 token）
 * @param getLocale 取当前界面语言（每次请求时调用）；不传则不补 Accept-Language
 * @returns 拦截器：请求头没有 Authorization（大小写不敏感）且有令牌时补 `Bearer <token>`；没有 Accept-Language（大小写不敏感）时补当前语言；
 *   原地修改并返回同一请求对象
 */
export function withLoginToken<T extends SwaggerRequest>(
  getToken: () => string | null,
  getLocale?: () => string | null,
): (req: T) => T {
  return (req) => {
    req.headers = req.headers ?? {}
    const names = Object.keys(req.headers).map((name) => name.toLowerCase())
    if (getLocale && !names.includes('accept-language')) {
      const locale = getLocale()
      if (locale) req.headers['Accept-Language'] = locale
    }
    if (!names.includes('authorization')) {
      const token = getToken()
      if (token) req.headers.Authorization = `Bearer ${token}`
    }
    return req
  }
}

/**
 * 物模型服务定义 REST 调用：产品下服务的增删改查（/api/v1/products/{productKey}/services）。
 * 读需要 product.read，写需要 product.manage；校验错误由服务端以 ProblemDetail.detail 返回。
 */

import { http } from './client'
import type { ServiceRequest, ServiceView } from './types'

const base = (productKey: string) => `/api/v1/products/${encodeURIComponent(productKey)}/services`
const one = (productKey: string, identifier: string) => `${base(productKey)}/${encodeURIComponent(identifier)}`

export const serviceApi = {
  list: (productKey: string) => http.get<ServiceView[]>(base(productKey)).then((r) => r.data),
  create: (productKey: string, req: ServiceRequest) => http.post<ServiceView>(base(productKey), req).then((r) => r.data),
  /** 修改服务；标识以路径参数为准 */
  update: (productKey: string, identifier: string, req: ServiceRequest) =>
    http.put<ServiceView>(one(productKey, identifier), req).then((r) => r.data),
  remove: (productKey: string, identifier: string) => http.delete(one(productKey, identifier)).then(() => undefined),
}

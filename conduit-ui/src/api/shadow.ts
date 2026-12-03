/**
 * 设备影子 REST 调用（/api/v1/devices/{deviceKey}/shadow）：读取、修改期望值、重新下发。
 * 读需要 device.read，写需要 device.command；错误码（ProblemDetail.code）：PROPERTY_NOT_WRITABLE、SHADOW_VERSION_CONFLICT（409）、
 * SHADOW_EMPTY（409）、DEVICE_DISABLED（409）、TOO_MANY_PROPERTIES、SHADOW_TOO_LARGE（400）。
 */

import { http } from './client'
import type { ShadowView } from './types'

const base = (deviceKey: string) => `/api/v1/devices/${encodeURIComponent(deviceKey)}/shadow`

export const shadowApi = {
  /** 读设备影子；从未设置时 version 为 0 */
  get: (deviceKey: string) => http.get<ShadowView>(base(deviceKey)).then((r) => r.data),
  /** 修改期望值（值为 null 即清除）；expectedVersion 不等于当前版本时 409 SHADOW_VERSION_CONFLICT */
  patch: (deviceKey: string, desired: Record<string, unknown>, expectedVersion?: number) =>
    http.patch<ShadowView>(`${base(deviceKey)}/desired`, { desired, expectedVersion }).then((r) => r.data),
  /** 期望值不变、版本加一并重新下发 */
  resync: (deviceKey: string) => http.post<ShadowView>(`${base(deviceKey)}/resync`).then((r) => r.data),
}

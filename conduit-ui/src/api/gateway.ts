/**
 * 网关与子设备 REST 调用（/api/v1/devices/{gatewayKey}/sub-devices，V0.4-D）：分页列出子设备（device.read）、
 * 批量绑定与解绑（device.manage，一次最多 200 台）。设备 Key 经 encodeURIComponent 拼进路径。
 * 错误码（ProblemDetail.code）：NOT_A_GATEWAY、GATEWAY_CANNOT_BE_CHILD、ALREADY_BOUND、TOO_MANY_SUB_DEVICES（400，每台网关最多 200 台）。
 */

import { http } from './client'
import type { DeviceView, PageView } from './types'

const base = (gatewayKey: string) => `/api/v1/devices/${encodeURIComponent(gatewayKey)}/sub-devices`

export const gatewayApi = {
  /** 网关的子设备，page 从 1 开始 */
  list: (gatewayKey: string, page: number, size: number) =>
    http.get<PageView<DeviceView>>(base(gatewayKey), { params: { page, size } }).then((r) => r.data),
  /** 绑定一批子设备；已绑定在该网关的是空操作，返回本次新绑定的台数 */
  bind: (gatewayKey: string, deviceKeys: string[]) =>
    http.post<{ bound: number }>(base(gatewayKey), { deviceKeys }).then((r) => r.data),
  /** 解绑一批子设备；返回本次实际解除的台数 */
  unbind: (gatewayKey: string, deviceKeys: string[]) =>
    http.post<{ unbound: number }>(`${base(gatewayKey)}/unbind`, { deviceKeys }).then((r) => r.data),
}

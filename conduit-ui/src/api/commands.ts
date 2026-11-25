/**
 * 设备指令 REST 调用（/api/v1/devices/{deviceKey}/commands）：下发（202 + PENDING 记录）、分页列表（按时间倒序）、单条查询。
 * 下发需要 device.command；失败时 ProblemDetail.code 区分 DEVICE_OFFLINE / DEVICE_DISABLED / TOO_MANY_PENDING（409）、
 * SERVICE_NOT_FOUND（404）、COMMAND_DISPATCH_UNCERTAIN（503，记录已建、结果以列表为准），参数错误为 400。
 */

import { http } from './client'
import type { CommandStatus, CommandView, PageView } from './types'

const base = (deviceKey: string) => `/api/v1/devices/${encodeURIComponent(deviceKey)}/commands`

export const commandApi = {
  /** 下发指令；params 为参数对象，按服务定义由服务端校验 */
  issue: (deviceKey: string, service: string, params: Record<string, unknown>) =>
    http.post<CommandView>(base(deviceKey), { service, params }).then((r) => r.data),
  /** 分页列出设备的指令；page 从 1 开始，status 可选 */
  list: (deviceKey: string, page: number, size: number, status?: CommandStatus) =>
    http.get<PageView<CommandView>>(base(deviceKey), { params: { page, size, status } }).then((r) => r.data),
  get: (deviceKey: string, id: string) =>
    http.get<CommandView>(`${base(deviceKey)}/${encodeURIComponent(id)}`).then((r) => r.data),
}

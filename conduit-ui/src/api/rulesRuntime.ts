/**
 * 规则运行时的 REST 调用（仅平台管理员）：状态总览、总线扩容、设备自检计数。
 */

import { http } from './client'
import type { DeviceCounter, RuntimeLayout, RulesRuntimeStatus } from './types'

export const rulesRuntimeApi = {
  status: () => http.get<RulesRuntimeStatus>('/api/v1/platform/rules-runtime').then((r) => r.data),
  /** 扩容：目标流条数只接受当前 S 的 2 倍，返回新布局 */
  scale: (streams: number) =>
    http.post<RuntimeLayout>('/api/v1/platform/bus/layout', { streams }).then((r) => r.data),
  counter: (deviceKey: string) =>
    http
      .get<DeviceCounter>(`/api/v1/platform/rules-runtime/devices/${encodeURIComponent(deviceKey)}/counter`)
      .then((r) => r.data),
}

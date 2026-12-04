/**
 * 在线轮换密钥 REST 调用（/api/v1/devices/{deviceKey}/credential-rotations，V0.4-B）：发起、分页查询轮换记录、取消。
 * 发起与取消需要 device.secret.rotate，查询需要 device.read。响应里没有任何密钥材料。
 * 错误码（ProblemDetail.code）：DEVICE_RETIRED、DEVICE_DISABLED、DEVICE_OFFLINE、ROTATION_STATE_CONFLICT（409），
 * CREDENTIAL_DISPATCH_FAILED（503，本次轮换已作废，可重新发起）。
 */

import { http } from './client'
import type { PageView, RotationView } from './types'

const base = (deviceKey: string) => `/api/v1/devices/${encodeURIComponent(deviceKey)}/credential-rotations`

export const credentialApi = {
  /** 发起在线轮换（取代进行中的轮换），返回 PENDING 轮换 */
  issue: (deviceKey: string) => http.post<RotationView>(base(deviceKey)).then((r) => r.data),
  /** 轮换记录，按时间倒序；page 从 1 开始 */
  list: (deviceKey: string, page: number, size: number) =>
    http.get<PageView<RotationView>>(base(deviceKey), { params: { page, size } }).then((r) => r.data),
  /** 取消进行中的轮换；已结束 409 ROTATION_STATE_CONFLICT */
  cancel: (deviceKey: string, id: string) =>
    http.post<RotationView>(`${base(deviceKey)}/${encodeURIComponent(id)}/cancel`).then((r) => r.data),
}

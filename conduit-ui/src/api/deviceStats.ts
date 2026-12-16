/**
 * 范围设备统计 REST 调用（V0.6-A spec 4.2）：GET /api/v1/device-stats。不放在 /devices/ 下，因为 stats 是合法的 deviceKey。
 * 范围参数同设备列表（都不给 = 调用者可见的全租户）；范围内超过上限 400 SCOPE_TOO_LARGE，编码不存在或不可见 400 ORGANIZATION_NOT_FOUND。
 */
import { http } from './client'
import type { DeviceStatsView } from './types'
import type { ScopeParams } from '@/utils/orgScope'

export const deviceStatsApi = {
  /** 统计范围内设备数；Redis 不可用时 online / offline 为 null */
  get: (p: ScopeParams = {}) => http.get<DeviceStatsView>('/api/v1/device-stats', { params: p }).then((r) => r.data),
}

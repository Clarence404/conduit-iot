/**
 * 多设备最新值 REST 调用（V0.6-A spec 4.1）：POST /api/v1/telemetry/latest/batch。按读请求处理（read-only 授权模式与只读用户可调）。
 * 1～200 项、每项 1～16 个属性（超限 400 TOO_MANY_ITEMS / TOO_MANY_PROPERTIES）；查不到的设备一律进 missing，不区分；
 * Redis 不可用 503 LATEST_UNAVAILABLE（不返回全 null）。null 值 = 未上报，显示「—」，不补 0。
 */
import { http } from './client'
import type { LatestBatchItem, LatestBatchView } from './types'

export const telemetryApi = {
  /** 读多台设备的指定属性最新值；超过 200 项由调用方分片 */
  latestBatch: (items: LatestBatchItem[]) =>
    http.post<LatestBatchView>('/api/v1/telemetry/latest/batch', { items }).then((r) => r.data),
}

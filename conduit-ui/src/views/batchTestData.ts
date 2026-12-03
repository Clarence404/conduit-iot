/** 批量任务页面测试的公共夹具：任务视图、设备明细与计数的默认值，可按需覆盖字段。 */
import type { BatchCounts, BatchItemView, BatchJobView } from '@/api/types'

/** 计数夹具：默认 100 台全部待执行 */
export function counts(patch: Partial<BatchCounts> = {}): BatchCounts {
  return { total: 100, pending: 100, running: 0, succeeded: 0, failed: 0, skipped: 0, unknown: 0, ...patch }
}

/** 任务夹具：默认是一个运行中的「设期望值」任务 */
export function job(patch: Partial<BatchJobView> = {}): BatchJobView {
  const base: BatchJobView = {
    id: 7,
    name: '逆变器限值 80%',
    type: 'SET_DESIRED',
    productKey: 'pk1',
    productName: '光伏逆变器',
    target: { type: 'PROJECT', projectCode: 'east', projectName: '华东示范项目' },
    payload: { desired: { powerLimit: 80 } },
    rate: 10,
    maxInFlight: 100,
    canarySize: 0,
    failureThreshold: 20,
    minSamplesForThreshold: 10,
    deadline: '2026-12-04T08:00:00Z',
    trackingUntil: null,
    state: 'RUNNING',
    pauseReason: null,
    counts: counts(),
    createdByName: 'admin',
    impersonated: false,
    resumedByName: null,
    resumedAt: null,
    createdAt: '2026-12-03T08:00:00Z',
    startedAt: '2026-12-03T08:00:01Z',
    finishedAt: null,
    waitingOnline: 0,
    thresholdSample: { finished: 0, failed: 0 },
    permissions: null,
    ...patch,
  }
  // 阈值样本默认等于累计数（从未继续过）；测试要模拟继续过的任务时显式传入
  if (!patch.thresholdSample) {
    const c = base.counts
    base.thresholdSample = { finished: c.succeeded + c.failed + c.unknown, failed: c.failed }
  }
  return base
}

/** 设备明细夹具 */
export function item(patch: Partial<BatchItemView> = {}): BatchItemView {
  return {
    seq: 1,
    deviceKey: 'dk1',
    deviceName: '1号逆变器',
    deviceDeleted: false,
    state: 'SUCCEEDED',
    reason: null,
    detail: null,
    refId: '3',
    attempts: 1,
    waitingOnline: false,
    nextAttemptAt: null,
    startedAt: '2026-12-03T08:00:02Z',
    finishedAt: '2026-12-03T08:00:03Z',
    ...patch,
  }
}

/** 告警相关组件测试的公共数据：告警行、详情与分页包装。 */
import type { AlarmDetail, AlarmView } from '@/api/alarms'

/** 一条活跃告警，可用 patch 覆盖任意字段 */
export function alarm(patch: Partial<AlarmView> = {}): AlarmView {
  return {
    id: 1,
    ruleId: 7,
    ruleName: '绕组温度过高',
    ruleType: 'THRESHOLD',
    severity: 'CRITICAL',
    productKey: 'pk1',
    productName: '变压器温控器',
    deviceKey: 'dk1',
    deviceName: '1号变压器',
    siteName: '默认站点',
    state: 'ACTIVE',
    status: 'ACTIVE',
    openedAt: '2026-12-11T01:00:00Z',
    openValue: '92.3',
    openMessage: '绕组温度 92.3 ℃ > 90 ℃ 持续 3 分钟',
    recoveredAt: null,
    recoverValue: null,
    recoverReason: null,
    ackedAt: null,
    ackedByName: null,
    ackNote: null,
    closedAt: null,
    canAck: true,
    ...patch,
  }
}

/** 单页分页结果 */
export function alarmPage(items: AlarmView[] = [alarm()]) {
  return { items, total: items.length, page: 1, size: 10 }
}

/** 告警详情：时间线故意乱序给出，界面须按时间排列 */
export function alarmDetail(patch: Partial<AlarmDetail> = {}): AlarmDetail {
  return {
    alarm: alarm(),
    events: [
      { kind: 'RECOVERED', at: '2026-12-11T01:30:00Z', value: '85.0', message: '已恢复', actorName: null, note: null },
      { kind: 'OPENED', at: '2026-12-11T01:00:00Z', value: '92.3', message: '开启', actorName: null, note: null },
    ],
    notifications: [],
    channelConfigured: true,
    ...patch,
  }
}

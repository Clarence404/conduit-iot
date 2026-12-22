/** 报表页面测试的公共数据（V0.6-C）：计划视图与运行视图的构造函数，字段与服务端 ReportDtos 一致。 */
import type { ReportRun, ReportSchedule } from '@/api/reports'

/** 一个可管理、已启用的周报计划；patch 覆盖任意字段 */
export function schedule(patch: Partial<ReportSchedule> = {}): ReportSchedule {
  return {
    id: 1,
    name: '告警周报',
    description: null,
    type: 'ALARM_SUMMARY',
    params: {},
    scope: { type: 'TENANT', code: null, name: null },
    frequency: 'WEEKLY',
    weekday: 1,
    sendTime: '08:00',
    timezone: 'Asia/Shanghai',
    recipients: [{ username: 'zhang', displayName: '张三' }],
    extraEmails: [],
    enabled: true,
    disabledReason: null,
    nextRunAt: '2026-12-28T00:00:00Z',
    ownerName: 'admin',
    lastRun: null,
    version: 3,
    createdByName: 'admin',
    updatedByName: 'admin',
    createdAt: '2026-12-16T00:00:00Z',
    updatedAt: '2026-12-16T00:00:00Z',
    permissions: { manage: true, download: true },
    ...patch,
  }
}

/** 一条已发送的定时运行；patch 覆盖任意字段 */
export function run(patch: Partial<ReportRun> = {}): ReportRun {
  return {
    id: 11,
    trigger: 'SCHEDULED',
    triggeredByName: null,
    periodStart: '2026-12-07T16:00:00Z',
    periodEnd: '2026-12-14T16:00:00Z',
    periodLabel: '2026-12-08~2026-12-14',
    state: 'SENT',
    reason: null,
    attempts: 1,
    lastError: null,
    rowCount: 12,
    sizeBytes: 2048,
    recipientCount: 2,
    createdAt: '2026-12-15T00:00:00Z',
    generatedAt: '2026-12-15T00:00:05Z',
    sentAt: '2026-12-15T00:00:10Z',
    canDownload: true,
    ...patch,
  }
}

/** 告警规则相关组件测试的公共数据：规则视图与分页包装。 */
import type { RuleView } from '@/api/alarmRules'

/** 一条启用的阈值规则，可用 patch 覆盖任意字段 */
export function rule(patch: Partial<RuleView> = {}): RuleView {
  return {
    id: 7,
    name: '绕组温度过高',
    type: 'THRESHOLD',
    severity: 'CRITICAL',
    enabled: true,
    productKey: 'pk1',
    productName: '变压器温控器',
    scopeProjectId: null,
    scopeProjectCode: null,
    scopeSiteId: null,
    scopeSiteCode: null,
    params: { property: 'oilTemp', op: 'GT', value: 90, durationMinutes: 3, recoverMinutes: 2 },
    extraEmails: [],
    description: null,
    version: 1,
    propertyMissing: false,
    activeAlarmCount: 0,
    createdByName: 'admin',
    createdAt: '2026-12-11T01:00:00Z',
    updatedAt: '2026-12-11T01:00:00Z',
    permissions: null,
    ...patch,
  }
}

/** 把规则包成分页结果 */
export function rulePage(items: RuleView[], page = 1, size = 10) {
  return { items, total: items.length, page, size }
}

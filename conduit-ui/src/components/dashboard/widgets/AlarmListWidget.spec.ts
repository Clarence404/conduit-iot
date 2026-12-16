/**
 * AlarmListWidget 组件测试（V0.6-A spec 4.3、5.3）：没有 alarm.read 时显示「无权查看告警」且不请求；按范围取活跃告警；
 * 选了部分级别时按级别分别查询后合并、按开启时间倒序取前 limit 条；点行进入告警详情。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AlarmListWidget from './AlarmListWidget.vue'
import { listAlarms, type AlarmSeverity, type AlarmView } from '@/api/alarms'
import type { AlarmListConfig } from '@/api/dashboards'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter } from '@/test/viewTestUtils'

vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))

function alarm(id: number, severity: AlarmSeverity, openedAt: string): AlarmView {
  return {
    id, ruleId: 1, ruleName: `规则-${id}`, ruleType: 'THRESHOLD', severity, productKey: 'pk', productName: null,
    deviceKey: `dk${id}`, deviceName: `设备-${id}`, siteName: null, state: 'ACTIVE', status: 'ACTIVE', openedAt,
    openValue: null, openMessage: null, recoveredAt: null, recoverValue: null, recoverReason: null, ackedAt: null,
    ackedByName: null, ackNote: null, closedAt: null, canAck: false,
  }
}

async function mountList(config: Partial<AlarmListConfig> = {}, user: Partial<UserView> = {}) {
  const router = createTestRouter()
  await router.push('/home')
  const w = mount(AlarmListWidget, {
    props: { config: { scope: { type: 'ASSET', code: 'a1' }, limit: 2, ...config }, round: { n: 0, manual: false } },
    global: { plugins: [createTestPinia(user), router, ElementPlus] },
  })
  await flushPromises()
  return { w, router }
}

describe('AlarmListWidget', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(listAlarms).mockImplementation(async (q) => {
      const all = [alarm(1, 'CRITICAL', '2026-12-15T10:00:00Z'), alarm(2, 'MINOR', '2026-12-15T12:00:00Z'), alarm(3, 'MAJOR', '2026-12-15T11:00:00Z')]
      const items = all.filter((a) => !q?.severity || a.severity === q.severity)
      return { items, total: items.length, page: 1, size: q?.size ?? 10 }
    })
  })

  it('noAlarmReadShowsHint', async () => {
    const { w } = await mountList({}, { authorizationEnforced: true, permissions: ['dashboard.read'], tenantPermissions: [] })
    expect(w.text()).toContain('无权查看告警')
    expect(listAlarms).not.toHaveBeenCalled()
  })

  it('lists active alarms in scope', async () => {
    const { w } = await mountList()
    expect(listAlarms).toHaveBeenCalledWith({ state: 'ACTIVE', assetCode: 'a1', includeDescendants: true, page: 1, size: 2 })
    expect(w.findAll('[data-test="alarm-row"]')).toHaveLength(2)
  })

  it('queries each selected severity and merges newest first', async () => {
    const { w } = await mountList({ severities: ['CRITICAL', 'MAJOR'] })
    expect(listAlarms).toHaveBeenCalledTimes(2)
    expect(vi.mocked(listAlarms).mock.calls.map((c) => c[0]?.severity)).toEqual(['CRITICAL', 'MAJOR'])
    expect(w.findAll('[data-test="alarm-row"]').map((r) => r.text())).toEqual([
      expect.stringContaining('规则-3'),
      expect.stringContaining('规则-1'),
    ])
  })

  it('rowLinksToAlarmDetail', async () => {
    const { w, router } = await mountList()
    await w.findAll('[data-test="alarm-row"]')[0].trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.name).toBe('alarm-detail')
    expect(router.currentRoute.value.params.id).toBe('2')
  })
})

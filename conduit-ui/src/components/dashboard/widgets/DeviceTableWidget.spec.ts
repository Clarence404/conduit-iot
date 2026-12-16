/**
 * DeviceTableWidget 组件测试（V0.6-A spec 5.3）：名称、在线、所选属性的最新值（无样本「—」）；
 * 超过 limit 时显示「仅显示前 N 台，共 M 台」并链到资产工作台的对应节点；范围不存在显示「范围不存在或无权查看」。
 */
import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import DeviceTableWidget from './DeviceTableWidget.vue'
import type { DeviceTableConfig } from '@/api/dashboards'
import type { DeviceView, LatestBatchDevice } from '@/api/types'
import type { LatestEntry, TableEntry } from '@/composables/useDashboardData'
import { createTestRouter } from '@/test/viewTestUtils'

function device(deviceKey: string, name: string): DeviceView {
  return { deviceKey, name, productKey: 'pk', status: 'ENABLED', online: deviceKey === 'b', lastReportAt: null, createdAt: '' }
}

function latest(deviceKey: string, value: number | null): LatestBatchDevice {
  return {
    deviceKey, deviceName: deviceKey, online: true,
    values: [{ identifier: 'pac', name: '交流功率', value, ts: 1, unit: 'kW', decimals: 1, type: 'DOUBLE', enumLabel: null }],
  }
}

async function mountTable(table: TableEntry | undefined, latestMap: Map<string, LatestEntry>, config: Partial<DeviceTableConfig> = {}) {
  const router = createTestRouter()
  await router.push('/home')
  const w = mount(DeviceTableWidget, {
    props: { config: { scope: { type: 'SITE', code: 's1' }, productKey: 'pk', properties: ['pac'], limit: 2, ...config }, table, latest: latestMap },
    global: { plugins: [ElementPlus, router] },
  })
  await flushPromises()
  return { w, router }
}

describe('DeviceTableWidget', () => {
  it('lists the given rows with latest values, — when not reported', async () => {
    const { w } = await mountTable(
      { status: 'ok', rows: [device('b', '乙'), device('a', '甲')], total: 2 },
      new Map<string, LatestEntry>([['a', latest('a', 3.21)], ['b', latest('b', null)]]),
    )
    const rows = w.findAll('.el-table__body tr')
    expect(rows).toHaveLength(2)
    expect(w.find('.el-table__header').text()).toContain('交流功率')
    const cells = w.findAll('[data-test="value-cell"]').map((c) => c.text())
    expect(cells.sort()).toEqual(['3.2 kW', '—'].sort())
    expect(w.find('[data-test="truncation"]').exists()).toBe(false)
  })

  it('marks a row whose device came back missing as 无权查看或已删除 instead of —', async () => {
    const { w } = await mountTable(
      { status: 'ok', rows: [device('a', '甲'), device('gone', '丙')], total: 2 },
      new Map<string, LatestEntry>([['a', latest('a', null)], ['gone', 'missing']]),
      { properties: ['pac', 'eday'] },
    )
    const rows = w.findAll('.el-table__body tr')
    expect(rows[0].findAll('[data-test="value-cell"]').map((c) => c.text())).toEqual(['—', '—'])
    expect(rows[1].findAll('[data-test="value-cell"]').map((c) => c.text())).toEqual(['无权查看或已删除', '无权查看或已删除'])
  })

  it('truncationNoteLinksToWorkbench', async () => {
    const { w, router } = await mountTable({ status: 'ok', rows: [device('a', '甲'), device('b', '乙')], total: 7 }, new Map())
    const note = w.find('[data-test="truncation"]')
    expect(note.text()).toContain('仅显示前 2 台，共 7 台')
    await note.find('a').trigger('click')
    await new Promise((r) => setTimeout(r))
    expect(router.currentRoute.value.name).toBe('assets')
    expect(router.currentRoute.value.query.node).toBe('SITE:s1')
  })

  it('shows the scope message and the error state', async () => {
    expect((await mountTable({ status: 'scopeNotFound' }, new Map())).w.text()).toContain('范围不存在或无权查看')
    expect((await mountTable({ status: 'error' }, new Map())).w.text()).toContain('加载失败，重试')
  })
})

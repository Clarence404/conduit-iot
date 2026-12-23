/**
 * BarWidget 组件测试（V0.6-A spec 5.3、5.5）：无样本的设备是空柱与「—」标注、不画 0；DESC / ASC 排序（无样本排最后）；
 * 查不到的设备标「无权查看或已删除」，其他柱照画。ECharts 整体 mock。
 */
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import BarWidget from './BarWidget.vue'
import WidgetChart from '../WidgetChart.vue'
import type { BarConfig } from '@/api/dashboards'
import type { LatestBatchDevice } from '@/api/types'
import type { LatestEntry } from '@/composables/useDashboardData'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))

function dev(deviceKey: string, value: number | null): LatestBatchDevice {
  return {
    deviceKey, deviceName: `名-${deviceKey}`, online: true,
    values: [{ identifier: 'eday', name: '日发电量', value, ts: value === null ? null : 1, unit: 'kWh', decimals: 1, type: 'DOUBLE', enumLabel: null }],
  }
}

function mountBar(entries: Record<string, LatestEntry>, sort: BarConfig['sort'] = 'NONE') {
  return mount(BarWidget, {
    props: { config: { property: 'eday', deviceKeys: Object.keys(entries), sort }, latest: new Map(Object.entries(entries)) },
    global: { plugins: [ElementPlus] },
  })
}

interface Opt {
  xAxis: { data: string[] }
  series: { data: (number | null)[] }[]
}

function option(w: ReturnType<typeof mountBar>): Opt {
  return w.findComponent(WidgetChart).props('option') as unknown as Opt
}

describe('BarWidget', () => {
  it('noSampleIsEmptyBarNotZero', () => {
    const w = mountBar({ a: dev('a', 12.34), b: dev('b', null) })
    expect(option(w).series[0].data).toEqual([12.34, null])
    expect(option(w).xAxis.data).toEqual(['名-a', '名-b（—）'])
  })

  it('sortDesc', () => {
    const w = mountBar({ a: dev('a', 5), b: dev('b', null), c: dev('c', 9), d: dev('d', 1) }, 'DESC')
    expect(option(w).xAxis.data).toEqual(['名-c', '名-a', '名-d', '名-b（—）'])
    expect(option(w).series[0].data).toEqual([9, 5, 1, null])
    const asc = mountBar({ a: dev('a', 5), b: dev('b', null), c: dev('c', 9) }, 'ASC')
    expect(option(asc).series[0].data).toEqual([5, 9, null])
  })

  it('marks missing devices and draws the others', () => {
    const w = mountBar({ a: dev('a', 3), gone: 'missing' })
    expect(option(w).xAxis.data).toEqual(['名-a'])
    expect(w.find('[data-test="missing-note"]').text()).toContain('gone')
    expect(w.find('[data-test="missing-note"]').text()).toContain('无权查看或已删除')
  })

  it('shows 加载失败，重试 when the latest load failed', () => {
    expect(mountBar({ a: 'error' }).text()).toContain('加载失败，重试')
  })
})

/**
 * GaugeWidget 组件测试（V0.6-A spec 5.3）：超出量程时指针停在端点、数字照实显示；无样本显示「—」且不画指针。
 * ECharts 整体 mock，断言交给图表的 option。
 */
import { describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import GaugeWidget from './GaugeWidget.vue'
import WidgetChart from '../WidgetChart.vue'
import type { LatestBatchDevice } from '@/api/types'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))

function dev(value: number | null): LatestBatchDevice {
  return {
    deviceKey: 'dk1', deviceName: '气象站', online: true,
    values: [{ identifier: 'irr', name: '辐照度', value, ts: value === null ? null : 1, unit: 'W/m²', decimals: 0, type: 'DOUBLE', enumLabel: null }],
  }
}

function mountGauge(value: number | null) {
  return mount(GaugeWidget, {
    props: { config: { deviceKey: 'dk1', property: 'irr', min: 0, max: 1200 }, latest: dev(value) },
    global: { plugins: [ElementPlus] },
  })
}

/** 交给图表的仪表盘数据值 */
function pointer(w: ReturnType<typeof mountGauge>): unknown {
  const option = w.findComponent(WidgetChart).props('option') as { series: { data: { value: unknown }[] }[] }
  return option.series[0].data[0]?.value
}

describe('GaugeWidget', () => {
  it('pointerClampedValueShownAsIs', () => {
    const high = mountGauge(1500)
    expect(pointer(high)).toBe(1200)
    expect(high.find('[data-test="value"]').text()).toBe('1500')

    const low = mountGauge(-30)
    expect(pointer(low)).toBe(0)
    expect(low.find('[data-test="value"]').text()).toBe('-30')

    const mid = mountGauge(600)
    expect(pointer(mid)).toBe(600)
  })

  it('shows — and no pointer without a sample', () => {
    const w = mountGauge(null)
    expect(w.find('[data-test="value"]').text()).toBe('—')
    const option = w.findComponent(WidgetChart).props('option') as { series: { data: unknown[] }[] }
    expect(option.series[0].data).toEqual([])
  })
})

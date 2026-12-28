/**
 * LineWidget 组件测试（V0.6-A spec 5.3、5.5）：按设备分组调历史接口；null 桶保留在序列里（断线、不补零）；两种单位用左右两个 y 轴；
 * 第三种单位的序列不画并在角标提示；查不到的设备该序列标「无权查看或已删除」，其他序列照画；时间范围变化或满 max(refresh, 1m) 才重查。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError } from 'axios'
import LineWidget from './LineWidget.vue'
import WidgetChart from '../WidgetChart.vue'
import { historyApi } from '@/api/history'
import type { LineSeries } from '@/api/dashboards'
import type { HistoryView, SeriesView } from '@/api/types'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))
vi.mock('@/api/history', () => ({ historyApi: { query: vi.fn() } }))

const T = 1_765_800_000_000

/** 各设备各属性的单位 */
const UNITS: Record<string, string> = { pac: 'kW', eday: 'kWh', temp: '℃' }

function series(identifier: string): SeriesView {
  return {
    identifier, name: `名-${identifier}`, dataType: 'DOUBLE', unit: UNITS[identifier] ?? null, decimals: 1, enumItems: null, mode: 'RAW',
    points: [[T, 1], [T + 60_000, null], [T + 120_000, 3]],
  }
}

function notFound() {
  return new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, {
    status: 404, data: { code: 'DEVICE_NOT_FOUND', detail: '设备不存在' }, statusText: '', headers: {}, config: {} as never,
  } as never)
}

interface Opt {
  yAxis: unknown[]
  series: { name: string; yAxisIndex: number; connectNulls: boolean; data: [number, number | null][] }[]
}

function option(w: ReturnType<typeof mount>): Opt {
  return w.findComponent(WidgetChart).props('option') as unknown as Opt
}

async function mountLine(list: LineSeries[], extra: Record<string, unknown> = {}) {
  const w = mount(LineWidget, {
    props: { config: { series: list }, range: { preset: '24h' }, round: { n: 0, manual: false }, refreshMs: 30_000, ...extra },
    global: { plugins: [ElementPlus] },
  })
  await flushPromises()
  return w
}

describe('LineWidget', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(historyApi.query).mockImplementation(async (deviceKey, properties, from, to): Promise<HistoryView> => {
      if (deviceKey === 'gone') throw notFound()
      return { deviceKey, from, to, bucketMs: null, series: properties.map(series) }
    })
  })

  afterEach(() => vi.useRealTimers())

  it('groups series by device into one history call each', async () => {
    await mountLine([
      { deviceKey: 'dk1', property: 'pac' },
      { deviceKey: 'dk2', property: 'pac' },
      { deviceKey: 'dk1', property: 'eday' },
    ])
    expect(historyApi.query).toHaveBeenCalledTimes(2)
    expect(vi.mocked(historyApi.query).mock.calls[0].slice(0, 2)).toEqual(['dk1', ['pac', 'eday']])
    expect(vi.mocked(historyApi.query).mock.calls[1].slice(0, 2)).toEqual(['dk2', ['pac']])
  })

  it('nullBucketsKeptInSeries', async () => {
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac', label: '一号功率' }])
    const s = option(w).series[0]
    expect(s.name).toBe('一号功率')
    expect(s.connectNulls).toBe(false)
    expect(s.data).toEqual([[T, 1], [T + 60_000, null], [T + 120_000, 3]])
  })

  it('twoUnitsUseTwoAxes', async () => {
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }, { deviceKey: 'dk1', property: 'temp' }])
    expect(option(w).yAxis).toHaveLength(2)
    expect(option(w).series.map((s) => s.yAxisIndex)).toEqual([0, 1])
    expect(w.find('[data-test="unit-note"]').exists()).toBe(false)
  })

  it('thirdUnitSeriesHiddenWithNote', async () => {
    const w = await mountLine([
      { deviceKey: 'dk1', property: 'pac' },
      { deviceKey: 'dk1', property: 'temp' },
      { deviceKey: 'dk2', property: 'eday' },
      { deviceKey: 'dk2', property: 'pac' },
    ])
    expect(option(w).series.map((s) => s.name)).toEqual(['dk1 · 名-pac', 'dk1 · 名-temp', 'dk2 · 名-pac'])
    expect(w.find('[data-test="unit-note"]').text()).toContain('单位超过两种，部分序列未显示')
  })

  it('deletedDeviceSeriesMarkedOthersDrawn', async () => {
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }, { deviceKey: 'gone', property: 'pac' }])
    expect(option(w).series.map((s) => s.name)).toEqual(['dk1 · 名-pac'])
    expect(w.find('[data-test="missing-note"]').text()).toContain('gone')
    expect(w.find('[data-test="missing-note"]').text()).toContain('无权查看或已删除')
    expect(w.text()).not.toContain('加载失败')
  })

  it('shows 加载失败，重试 when a query fails for another reason', async () => {
    vi.mocked(historyApi.query).mockRejectedValue(new Error('boom'))
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }])
    expect(w.text()).toContain('加载失败，重试')
    await w.find('[data-test="widget-retry"]').trigger('click')
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(2)
  })

  it('refetches on range change and only every max(refresh, 1m) on refresh rounds', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(T)
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }])
    expect(historyApi.query).toHaveBeenCalledTimes(1)

    vi.setSystemTime(T + 30_000)
    await w.setProps({ round: { n: 1, manual: false } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(1)

    vi.setSystemTime(T + 61_000)
    await w.setProps({ round: { n: 2, manual: false } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(2)

    await w.setProps({ round: { n: 3, manual: true } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(3)

    await w.setProps({ range: { preset: '1h' } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(4)
    const [, , from, to] = vi.mocked(historyApi.query).mock.calls[3]
    expect(to - from).toBe(3_600_000)
  })
  it('refetches ranges longer than a day only every 5 minutes on refresh rounds', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(T)
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }], { range: { preset: '30d' } })
    expect(historyApi.query).toHaveBeenCalledTimes(1)

    vi.setSystemTime(T + 4 * 60_000)
    await w.setProps({ round: { n: 1, manual: false } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(1)

    vi.setSystemTime(T + 5 * 60_000)
    await w.setProps({ round: { n: 2, manual: false } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(2)
  })

  it('does not start another history query while one is in flight, and refetches once for a range change made meanwhile', async () => {
    const pending: ((v: HistoryView) => void)[] = []
    vi.mocked(historyApi.query).mockImplementation(
      (deviceKey, properties, from, to) =>
        new Promise<HistoryView>((resolve) => pending.push(() => resolve({ deviceKey, from, to, bucketMs: null, series: properties.map(series) }))),
    )
    const w = await mountLine([{ deviceKey: 'dk1', property: 'pac' }])
    // 看板首轮紧跟挂载到来（自动与手动）：挂载时的查询还没返回，不再发
    await w.setProps({ round: { n: 1, manual: false } })
    await w.setProps({ round: { n: 2, manual: true } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(1)

    // 进行中改时间范围：等这一次返回后按新范围补查一次
    await w.setProps({ range: { preset: '1h' } })
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(1)
    pending.shift()!({} as HistoryView)
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(2)
    const [, , from, to] = vi.mocked(historyApi.query).mock.calls[1]
    expect(to - from).toBe(3_600_000)
    pending.shift()!({} as HistoryView)
    await flushPromises()
    expect(historyApi.query).toHaveBeenCalledTimes(2)
    expect(w.find('[data-test="widget-retry"]').exists()).toBe(false)
  })
})

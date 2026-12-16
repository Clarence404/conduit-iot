/**
 * useDashboardData 单元测试（V0.6-A spec 5.3）：最新值需求合并去重为一次请求、按 200 项分片、页面隐藏时不轮询、
 * 上一轮未完成不发下一轮（Review Focus 2）、查不到的设备逐台记为 missing、DEVICE_TABLE 先取设备列表再取最新值。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, nextTick, ref, type EffectScope } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { chunk, collectLatestRequests, useDashboardData } from './useDashboardData'
import { telemetryApi } from '@/api/telemetry'
import { deviceApi } from '@/api/devices'
import type { DashboardRefresh, DashboardWidget } from '@/api/dashboards'
import type { DeviceView, LatestBatchView } from '@/api/types'

vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn() } }))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn() } }))

function value(id: string, deviceKey: string, property: string): DashboardWidget {
  return { id, type: 'VALUE', x: 0, y: 0, w: 4, h: 2, config: { deviceKey, property } }
}

function device(deviceKey: string): DeviceView {
  return { deviceKey, name: deviceKey, productKey: 'pk', status: 'ENABLED', online: true, lastReportAt: null, createdAt: '' }
}

function setVisibility(state: 'visible' | 'hidden') {
  Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => state })
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => state === 'hidden' })
  document.dispatchEvent(new Event('visibilitychange'))
}

let scope: EffectScope | null = null

function run(widgets: DashboardWidget[], refresh: DashboardRefresh = '10s') {
  scope = effectScope()
  return scope.run(() => useDashboardData(ref(widgets), ref(refresh)))!
}

describe('collectLatestRequests and chunk', () => {
  it('mergesLatestIntoOneRequest', () => {
    const widgets: DashboardWidget[] = [
      value('v1', 'dk1', 'pac'),
      { id: 'g1', type: 'GAUGE', x: 0, y: 0, w: 4, h: 2, config: { deviceKey: 'dk1', property: 'pac', min: 0, max: 10 } },
      { id: 'b1', type: 'BAR', x: 0, y: 0, w: 4, h: 2, config: { property: 'eday', deviceKeys: ['dk1', 'dk2'], sort: 'NONE' } },
      { id: 't1', type: 'DEVICE_TABLE', x: 0, y: 0, w: 4, h: 2, config: { scope: { type: 'TENANT' }, productKey: 'pk', properties: ['pac', 'temp'] } },
      { id: 'x1', type: 'TEXT', x: 0, y: 0, w: 4, h: 2, config: { text: 'a' } },
    ]
    expect(collectLatestRequests(widgets, new Map([['t1', ['dk2', 'dk3']]]))).toEqual([
      { deviceKey: 'dk1', properties: ['pac', 'eday'] },
      { deviceKey: 'dk2', properties: ['eday', 'pac', 'temp'] },
      { deviceKey: 'dk3', properties: ['pac', 'temp'] },
    ])
  })

  it('chunks into pieces of at most 200', () => {
    expect(chunk(Array.from({ length: 401 }, (_, i) => i)).map((c) => c.length)).toEqual([200, 200, 1])
    expect(chunk([])).toEqual([])
  })
})

describe('useDashboardData', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.useFakeTimers()
    setVisibility('visible')
    vi.mocked(telemetryApi.latestBatch).mockImplementation(async (items) => ({
      items: items.map((i) => ({ deviceKey: i.deviceKey, deviceName: i.deviceKey, online: true, values: [] })),
      missing: [],
    }))
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device('dk9')], total: 3, page: 1, size: 20 })
  })

  afterEach(() => {
    scope?.stop()
    scope = null
    vi.useRealTimers()
    setVisibility('visible')
  })

  it('mergesLatestIntoOneRequest: one latest call per round for all value widgets', async () => {
    run([value('v1', 'dk1', 'pac'), value('v2', 'dk1', 'eday'), value('v3', 'dk2', 'pac')])
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    expect(telemetryApi.latestBatch).toHaveBeenCalledWith([
      { deviceKey: 'dk1', properties: ['pac', 'eday'] },
      { deviceKey: 'dk2', properties: ['pac'] },
    ])
  })

  it('shardsAt200Items', async () => {
    run(Array.from({ length: 30 }, (_, i) => ({
      id: `b${i}`, type: 'BAR', x: 0, y: 0, w: 2, h: 2,
      config: { property: 'p', deviceKeys: Array.from({ length: 20 }, (_, j) => `d${i * 20 + j}`), sort: 'NONE' },
    }) as DashboardWidget))
    await flushPromises()
    expect(vi.mocked(telemetryApi.latestBatch).mock.calls.map((c) => c[0].length)).toEqual([200, 200, 200])
  })

  it('fetches the device list for DEVICE_TABLE with size = limit before the latest call', async () => {
    const data = run([{ id: 't1', type: 'DEVICE_TABLE', x: 0, y: 0, w: 4, h: 2, config: { scope: { type: 'SITE', code: 's1' }, productKey: 'pk', properties: ['pac'], limit: 5 } }])
    await flushPromises()
    expect(deviceApi.list).toHaveBeenCalledWith({ productKey: 'pk', siteCode: 's1', sort: 'name', page: 1, size: 5 })
    expect(telemetryApi.latestBatch).toHaveBeenCalledWith([{ deviceKey: 'dk9', properties: ['pac'] }])
    expect(data.tables.value.get('t1')).toEqual({ status: 'ok', rows: [device('dk9')], total: 3 })
  })

  it('asks the server for the first N by name and keeps its order', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [{ ...device('k1'), name: '乙' }, { ...device('k2'), name: '甲' }], total: 2, page: 1, size: 20 })
    const data = run([{ id: 't1', type: 'DEVICE_TABLE', x: 0, y: 0, w: 4, h: 2, config: { scope: { type: 'TENANT' }, productKey: 'pk', properties: [] } }])
    await flushPromises()
    const t = data.tables.value.get('t1')
    expect(t?.status === 'ok' && t.rows.map((r) => r.deviceKey)).toEqual(['k1', 'k2'])
    expect(deviceApi.list).toHaveBeenCalledWith({ productKey: 'pk', sort: 'name', page: 1, size: 20 })
    expect(telemetryApi.latestBatch).not.toHaveBeenCalled()
  })

  it('missingMarkedPerDevice', async () => {
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({
      items: [{ deviceKey: 'dk1', deviceName: '一号', online: true, values: [] }],
      missing: ['gone'],
    } satisfies LatestBatchView)
    const data = run([value('v1', 'dk1', 'pac'), value('v2', 'gone', 'pac')])
    await flushPromises()
    expect(data.latest.value.get('gone')).toBe('missing')
    expect(data.latest.value.get('dk1')).toMatchObject({ deviceName: '一号' })
    expect(data.lastRefreshedAt.value).not.toBeNull()
  })

  it('marks devices of a failed shard as error and keeps others', async () => {
    vi.mocked(telemetryApi.latestBatch).mockRejectedValue(new Error('503'))
    const data = run([value('v1', 'dk1', 'pac')])
    await flushPromises()
    expect(data.latest.value.get('dk1')).toBe('error')
  })

  it('polls at the refresh interval while visible', async () => {
    run([value('v1', 'dk1', 'pac')], '10s')
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(2)
  })

  it('noPollingWhenHidden', async () => {
    setVisibility('hidden')
    run([value('v1', 'dk1', 'pac')], '10s')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(60_000)
    expect(telemetryApi.latestBatch).not.toHaveBeenCalled()

    setVisibility('visible')
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)

    setVisibility('hidden')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
  })

  it('slowRefreshDoesNotOverlap', async () => {
    let release: (v: LatestBatchView) => void = () => {}
    vi.mocked(telemetryApi.latestBatch).mockImplementation(() => new Promise((r) => { release = r }))
    const data = run([value('v1', 'dk1', 'pac')], '10s')
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)

    // 慢请求挂着：超过多个间隔、再手动刷新，都不发下一轮
    await vi.advanceTimersByTimeAsync(45_000)
    const manual = data.refreshNow()
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)

    release({ items: [], missing: [] })
    await manual
    await flushPromises()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(2)
  })

  it('does not poll when refresh is off but still loads once and on demand', async () => {
    const data = run([value('v1', 'dk1', 'pac')], 'off')
    await flushPromises()
    await vi.advanceTimersByTimeAsync(600_000)
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(1)
    await data.refreshNow()
    expect(telemetryApi.latestBatch).toHaveBeenCalledTimes(2)
    await nextTick()
  })
})

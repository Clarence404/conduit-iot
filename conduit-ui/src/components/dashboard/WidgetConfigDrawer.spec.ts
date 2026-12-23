/**
 * WidgetConfigDrawer 组件测试（V0.6-A spec 5.3、5.6）：新增（选类型 → 配置 → 放到最下方）、修改（保留 id 与位置）、删除；
 * 设备选择只列设备列表接口返回的设备；折线第三种单位不能保存并说明；文本限 2000 字；抽屉内预览随配置即时变化。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import WidgetConfigDrawer from './WidgetConfigDrawer.vue'
import DevicePicker from './DevicePicker.vue'
import type { DashboardWidget } from '@/api/dashboards'
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import { telemetryApi } from '@/api/telemetry'
import { productApi } from '@/api/products'
import { clearPropertyCache } from '@/utils/deviceProperties'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { deviceView, page, propertyView } from './dashboardTestData'
import { setLocale } from '@/i18n'

vi.mock('@/utils/echarts', () => ({
  chartLocale: () => 'ZH',
  echarts: { init: vi.fn(() => ({ setOption: vi.fn(), dispose: vi.fn(), resize: vi.fn() })) },
}))
vi.mock('@/api/devices', () => ({ deviceApi: { list: vi.fn(), get: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/telemetry', () => ({ telemetryApi: { latestBatch: vi.fn() } }))
vi.mock('@/api/history', () => ({ historyApi: { query: vi.fn() } }))
vi.mock('@/api/deviceStats', () => ({ deviceStatsApi: { get: vi.fn() } }))
vi.mock('@/api/alarms', () => ({ listAlarms: vi.fn() }))
vi.mock('@/api/organization', () => ({ organizationApi: { tree: vi.fn().mockResolvedValue({ nodes: [] }) } }))

const EXISTING: DashboardWidget[] = [{ id: 'w-1', type: 'TEXT', title: '说明', x: 0, y: 0, w: 6, h: 4, config: { text: '原文' } }]

const mounted: VueWrapper[] = []

function mountDrawer(widget: DashboardWidget | null, widgets: DashboardWidget[] = EXISTING, plugins: unknown[] = []) {
  const wrapper = mount(WidgetConfigDrawer, {
    props: { modelValue: true, widget, widgets, range: { preset: '24h' } },
    global: { plugins: [createTestPinia(), ElementPlus, ...(plugins as never[])] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  return wrapper
}

function saveButton(w: VueWrapper) {
  return w.find('[data-test="drawer-save"]')
}

describe('WidgetConfigDrawer', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    clearPropertyCache()
    vi.mocked(deviceApi.list).mockResolvedValue(page([deviceView('dk1', '一号逆变器'), deviceView('dk2', '二号逆变器')]) as never)
    vi.mocked(productApi.list).mockResolvedValue(page([{ productKey: 'pk-inv', name: '光伏逆变器' }]) as never)
    vi.mocked(telemetryApi.latestBatch).mockResolvedValue({ items: [], missing: [] })
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('addConfigureDeleteWidget', async () => {
    // 新增：选类型 → 填内容 → 保存，放到现有组件下方
    const add = mountDrawer(null)
    await settle()
    await add.find('[data-test="type-TEXT"]').trigger('click')
    await add.find('[data-test="title-input"] input').setValue('欢迎')
    await add.find('[data-test="text-input"] textarea').setValue('今日巡检正常')
    await saveButton(add).trigger('click')
    const saved = (add.emitted('save') as DashboardWidget[][])[0][0]
    expect(saved).toMatchObject({ id: 'w-2', type: 'TEXT', title: '欢迎', x: 0, y: 4, config: { text: '今日巡检正常' } })
    expect(add.emitted('update:modelValue')).toEqual([[false]])

    // 修改：保留 id 与位置
    const edit = mountDrawer(EXISTING[0])
    await settle()
    expect(edit.find('[data-test="type-TEXT"]').exists()).toBe(false)
    await edit.find('[data-test="text-input"] textarea').setValue('新的说明')
    await saveButton(edit).trigger('click')
    expect((edit.emitted('save') as DashboardWidget[][])[0][0]).toEqual({ ...EXISTING[0], config: { text: '新的说明' } })

    // 删除
    await edit.find('[data-test="drawer-remove"]').trigger('click')
    expect(edit.emitted('remove')).toEqual([['w-1']])
  })

  it('devicePickerListsOnlyVisibleDevices', async () => {
    const w = mountDrawer(null)
    await settle()
    await w.find('[data-test="type-VALUE"]').trigger('click')
    await settle()
    const picker = w.findComponent(DevicePicker)
    expect(picker.exists()).toBe(true)
    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ page: 1, size: 20, sort: 'name' }))
    expect((picker.vm as unknown as { options: { value: string }[] }).options.map((o) => o.value)).toEqual(['dk1', 'dk2'])
    expect(picker.findComponent({ name: 'ElSelect' }).props('allowCreate')).toBe(false)
    // 没选设备时不能保存
    expect(saveButton(w).attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="drawer-error"]').text()).toContain('请选择设备')
  })

  it('lineRejectsThirdUnit', async () => {
    vi.mocked(deviceApi.get).mockImplementation(async (key: string) => deviceView(key, key))
    vi.mocked(thingModelApi.list).mockResolvedValue([
      propertyView('pac', '交流功率', 'DOUBLE', 'kW'),
      propertyView('temp', '温度', 'DOUBLE', '℃'),
      propertyView('eday', '日发电量', 'DOUBLE', 'kWh'),
    ])
    const line: DashboardWidget = {
      id: 'l1', type: 'LINE', x: 0, y: 4, w: 12, h: 8,
      config: { series: [{ deviceKey: 'dk1', property: 'pac' }, { deviceKey: 'dk1', property: 'temp' }] },
    }
    const ok = mountDrawer(line)
    await settle()
    expect(saveButton(ok).attributes('disabled')).toBeUndefined()

    const bad = mountDrawer({ ...line, config: { series: [...line.config.series, { deviceKey: 'dk2', property: 'eday' }] } })
    await settle()
    expect(saveButton(bad).attributes('disabled')).toBeDefined()
    expect(bad.find('[data-test="drawer-error"]').text()).toContain('单位超过两种')
    expect(bad.find('[data-test="drawer-error"]').text()).toContain('kWh')
  })

  it('lineWaitsForKnownUnits', async () => {
    const line: DashboardWidget = { id: 'l1', type: 'LINE', x: 0, y: 4, w: 12, h: 8, config: { series: [{ deviceKey: 'dk1', property: 'pac' }] } }
    // 单位读取中：不能保存
    const pending: (() => void)[] = []
    const release = () => pending.splice(0).forEach((r) => r())
    vi.mocked(deviceApi.get).mockImplementation((key: string) => new Promise((resolve) => {
      pending.push(() => resolve(deviceView(key, key)))
    }))
    vi.mocked(thingModelApi.list).mockResolvedValue([propertyView('pac', '交流功率', 'DOUBLE', 'kW')])
    const w = mountDrawer(line)
    await settle()
    expect(saveButton(w).attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="drawer-error"]').text()).toContain('正在读取序列单位')
    release()
    await settle()
    expect(saveButton(w).attributes('disabled')).toBeUndefined()

    // 单位无法确定（设备查不到）：不能保存并说明
    clearPropertyCache()
    vi.mocked(deviceApi.get).mockRejectedValue(new Error('404'))
    const bad = mountDrawer(line)
    await settle()
    expect(saveButton(bad).attributes('disabled')).toBeDefined()
    expect(bad.find('[data-test="drawer-error"]').text()).toContain('第 1 条序列的单位无法确定')
  })

  it('textLimitedTo2000', async () => {
    const w = mountDrawer(EXISTING[0])
    await settle()
    await w.find('[data-test="text-input"] textarea').setValue('字'.repeat(2000))
    expect(saveButton(w).attributes('disabled')).toBeUndefined()
    await w.find('[data-test="text-input"] textarea').setValue('字'.repeat(2001))
    expect(saveButton(w).attributes('disabled')).toBeDefined()
    expect(w.find('[data-test="drawer-error"]').text()).toContain('文本不能超过 2000 字')
  })

  it('previewUpdatesLive', async () => {
    const w = mountDrawer(EXISTING[0])
    await settle()
    expect(w.find('[data-test="widget-preview"] [data-test="text"]').text()).toBe('原文')
    await w.find('[data-test="text-input"] textarea').setValue('实时预览')
    await w.find('[data-test="title-input"] input').setValue('新标题')
    expect(w.find('[data-test="widget-preview"] [data-test="text"]').text()).toBe('实时预览')
    expect(w.find('[data-test="widget-preview"] [data-test="widget-title"]').text()).toBe('新标题')
  })

  it('shows the eight widget types and form hints in English', async () => {
    document.body.innerHTML = ''
    vi.mocked(deviceApi.list).mockResolvedValue(page([deviceView('dk1', 'Inverter one')]) as never)
    vi.mocked(productApi.list).mockResolvedValue(page([{ productKey: 'pk-inv', name: 'Inverters' }]) as never)
    setLocale('en', { persist: false })
    const w = mountDrawer(null, [], [createTestRouter()])
    await settle()
    const names = w.findAll('.type').map((b) => b.text())
    expect(names).toEqual(['Value', 'Gauge', 'Line', 'Bar chart', 'Device status', 'Device table', 'Alarm list', 'Text'])
    expect(document.body.textContent).toContain('Add widget')
    expect(document.body.textContent).toContain('Choose a widget type')
    for (const type of ['VALUE', 'GAUGE', 'LINE', 'BAR', 'DEVICE_STATUS', 'DEVICE_TABLE', 'ALARM_LIST', 'TEXT']) {
      await w.find(`[data-test="type-${type}"]`).trigger('click')
      await settle()
      expect(document.body.textContent).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
    }
  })
})

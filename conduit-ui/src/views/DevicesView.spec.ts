/**
 * DevicesView 组件测试：首屏第 1 页 10 条、筛选栏查询与重置、在线圆点与启用标签、操作列启用/禁用、
 * 翻页/空态/新建默认产品只用已应用的筛选条件、「刷新」保持当前页、首次加载失败显示「加载失败」并可重试。
 * V0.6-B「导出 CSV」：按已应用的筛选导出并保存、超过 5 万行直接提示不发请求、导出中禁用、429 与在线状态缺失提示。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import DevicesView from './DevicesView.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { organizationApi } from '@/api/organization'
import { invalidateOrgTree } from '@/utils/orgScope'
import { deviceApi } from '@/api/devices'
import { productApi } from '@/api/products'
import type { DeviceView, Role } from '@/api/types'
import { setLocale } from '@/i18n'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { exportDevices } from '@/api/exports'
import { downloadBlob } from '@/utils/download'
import { AxiosError, AxiosHeaders } from 'axios'

const NOW = Date.UTC(2026, 9, 15, 8, 0, 0)

vi.mock('@/api/devices', () => ({
  deviceApi: { list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), resetSecret: vi.fn(), remove: vi.fn(), latest: vi.fn() },
}))
vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn() },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))
vi.mock('@/api/deviceImports', () => ({ deviceImportApi: { preview: vi.fn(), commit: vi.fn() } }))
vi.mock('@/api/exports', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/exports')>()),
  exportDevices: vi.fn(),
}))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn(), downloadText: vi.fn(), downloadJson: vi.fn() }))
vi.mock('@/api/products', () => ({
  productApi: { list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() },
}))

function device(patch: Partial<DeviceView> = {}): DeviceView {
  return {
    deviceKey: 'dk1',
    name: '1号楼配电室 电表01',
    productKey: 'pk1',
    status: 'ENABLED',
    online: true,
    lastReportAt: NOW - 120_000,
    createdAt: '2026-10-01T00:00:00Z',
    ...patch,
  }
}

async function mountView(url = '/devices', role: Role = 'TENANT_ADMIN') {
  const router = createTestRouter()
  await router.push(url)
  await router.isReady()
  const wrapper = mount(DevicesView, {
    global: { plugins: [createTestPinia({ role }), router, ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, router }
}

describe('DevicesView', () => {
  beforeEach(() => {
    // 只固定 Date：「2 分钟前」依赖当前时间，不能随运行时刻漂移；其余计时器保持真实
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(NOW)
    vi.clearAllMocks()
    vi.mocked(productApi.list).mockResolvedValue({
      items: [
        {
          productKey: 'pk1',
          name: '三相电表（演示）',
          description: null,
          codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10,
          propertyCount: 8,
          deviceCount: 1,
          onlineCount: 1,
          createdAt: '2026-10-01T00:00:00Z',
        },
      ],
      total: 1,
      page: 1,
      size: 100,
    })
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device()], total: 1, page: 1, size: 10 })
    invalidateOrgTree()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: [], nodeCount: 0 })
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('loads the first page with 10 rows and no filters', async () => {
    const { wrapper } = await mountView()

    expect(deviceApi.list).toHaveBeenCalledWith({ productKey: undefined, keyword: undefined, page: 1, size: 10 })
    wrapper.unmount()
  })
  it('shows write buttons only for the device with a writable grant', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({items: [device({ permissions: ['device.manage', 'device.secret.rotate'] }), device({ deviceKey: 'dk2', permissions: ['device.read'] })], total: 2, page: 1, size: 10})
    const { wrapper } = await mountView()
    const rows=wrapper.findAll('.el-table__body tbody tr')
    expect(rows[0]!.text()).toContain('删除')
    // 重置密钥已移到设备详情「凭据」标签（V0.4-B）
    expect(rows[0]!.text()).not.toContain('重置密钥')
    expect(rows[1]!.text()).not.toContain('删除')
    wrapper.unmount()
  })

  it('opens the batch job wizard with the applied product filter, and hides the entry from viewers', async () => {
    const { wrapper, router } = await mountView('/devices?productKey=pk1')
    await wrapper.find('[data-test="batch-create"]').trigger('click')
    await settle()
    expect(router.currentRoute.value.name).toBe('batch-job-create')
    expect(router.currentRoute.value.query.productKey).toBe('pk1')
    wrapper.unmount()
    const viewer = await mountView('/devices', 'TENANT_VIEWER')
    expect(viewer.wrapper.find('[data-test="batch-create"]').exists()).toBe(false)
    viewer.wrapper.unmount()
  })

  it('searches with the keyword and resets the filters', async () => {
    const { wrapper } = await mountView()

    await wrapper.find('.filter-bar .keyword input').setValue(' 电表01 ')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith({ productKey: undefined, keyword: '电表01', page: 1, size: 10 })

    await wrapper.findAll('.filter-bar button').find((b) => b.text() === '重置')!.trigger('click')
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith({ productKey: undefined, keyword: undefined, page: 1, size: 10 })
    wrapper.unmount()
  })

  it('shows the online dot, the enabled tag, the product name and the relative report time', async () => {
    const { wrapper } = await mountView()

    const text = wrapper.find('.el-table').text()
    expect(text).toContain('在线')
    expect(text).toContain('启用')
    expect(text).toContain('三相电表（演示）')
    expect(text).toContain('2 分钟前')
    wrapper.unmount()
  })

  it('shows a firmware version column with — for devices that never reported one (V0.4-C)', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({
      items: [device({ firmwareVersion: '1.1.0' }), device({ deviceKey: 'dk2', name: '2号电表', firmwareVersion: null })],
      total: 2,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountView()

    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toContain('固件版本')
    const cells = wrapper.findAll('[data-test="firmware-cell"]').map((c) => c.text())
    expect(cells).toEqual(['1.1.0', '—'])
    wrapper.unmount()
  })

  it('disables a device from the action column', async () => {
    vi.mocked(deviceApi.update).mockResolvedValue(device({ status: 'DISABLED' }))
    const { wrapper } = await mountView()

    await wrapper.findAll('.el-table button').find((b) => b.text() === '禁用')!.trigger('click')
    await settle()

    expect(deviceApi.update).toHaveBeenCalledWith('dk1', '1号楼配电室 电表01', 'DISABLED')
    expect(wrapper.find('.el-table').text()).toContain('禁用')
    expect(wrapper.findAll('.el-table button').some((b) => b.text() === '启用')).toBe(true)
    wrapper.unmount()
  })
  it('keeps using the applied filters, not unsubmitted input, for paging and the create default', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as {
      filters: { productKey: string; keyword: string }
      filtered: boolean
      createForm: { productKey: string }
      openCreate(): void
    }

    // 已应用：电表01；之后又在输入框里改了关键字和产品但没有点查询
    await wrapper.find('.filter-bar .keyword input').setValue('电表01')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    await wrapper.find('.filter-bar .keyword input').setValue('别的')
    vm.filters.productKey = 'pk-other'

    expect(vm.filtered).toBe(true)
    vm.openCreate()
    expect(vm.createForm.productKey).toBe('pk1')

    wrapper.findComponent({ name: 'ElPagination' }).vm.$emit('current-change', 2)
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith({ productKey: undefined, keyword: '电表01', page: 1, size: 10 })
    wrapper.unmount()
  })

  it('does not treat unsubmitted input as a filter', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as {
      filters: { productKey: string; keyword: string }
      filtered: boolean
      createForm: { productKey: string }
      openCreate(): void
    }

    await wrapper.find('.filter-bar .keyword input').setValue('还没查询')
    vm.filters.productKey = 'pk-other'

    expect(vm.filtered).toBe(false)
    vm.openCreate()
    expect(vm.createForm.productKey).toBe('pk1')
    wrapper.unmount()
  })

  it('refreshes the current page without going back to page 1', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device()], total: 35, page: 3, size: 10 })
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { page: number }
    vm.page = 3
    await settle()

    await wrapper.findAll('button').find((b) => b.text() === '刷新')!.trigger('click')
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith({ productKey: undefined, keyword: undefined, page: 3, size: 10 })
    wrapper.unmount()
  })

  it('shows a retryable failure state instead of the create guide when the first load fails', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    vi.mocked(deviceApi.list).mockRejectedValueOnce(new Error('服务不可用'))
    const { wrapper } = await mountView()

    const empty = wrapper.find('.el-empty')
    expect(empty.text()).toContain('加载失败')
    expect(empty.text()).not.toContain('还没有设备')

    await empty.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await settle()

    expect(deviceApi.list).toHaveBeenCalledTimes(2)
    expect(wrapper.find('.el-table').text()).toContain('1号楼配电室 电表01')
    wrapper.unmount()
  })

  /** 在 el-select 里选择某一项：打开下拉后点击含该文案的选项 */
  async function pick(wrapper: Awaited<ReturnType<typeof mountView>>['wrapper'], testId: string, label: string) {
    const select = wrapper.find(`[data-test="${testId}"]`)
    await select.find('.el-select__wrapper').trigger('click')
    await settle()
    const opts = Array.from(document.body.querySelectorAll('.el-select-dropdown__item')).filter((el) => el.textContent?.trim() === label)
    const opt = opts[opts.length - 1] as HTMLElement
    opt.click()
    await settle()
  }

  it('sends online and status filters and syncs them to the route query', async () => {
    const { wrapper, router } = await mountView()
    await pick(wrapper, 'filter-online', '在线')
    await pick(wrapper, 'filter-status', '禁用')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith({ online: true, status: 'DISABLED', page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({ online: 'true', status: 'DISABLED' })
    wrapper.unmount()
  })

  it('shows 批量导入 only to identities with device.manage (V0.4-B)', async () => {
    const admin = await mountView()
    expect(admin.wrapper.find('[data-test="device-import"]').exists()).toBe(true)
    admin.wrapper.unmount()

    const viewer = await mountView('/devices', 'TENANT_VIEWER')
    expect(viewer.wrapper.find('[data-test="device-import"]').exists()).toBe(false)
    viewer.wrapper.unmount()
  })

  it('shows a grey 已退役 tag and no enable toggle for a retired device', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [device({ status: 'RETIRED', online: false })], total: 1, page: 1, size: 10 })
    const { wrapper } = await mountView()

    const tag = wrapper.find('.el-table .el-tag')
    expect(tag.text()).toBe('已退役')
    expect(tag.classes()).toContain('el-tag--info')
    // 只看数据行（el-table 另有一份隐藏的列模板）
    const labels = wrapper.findAll('.el-table__body button').map((b) => b.text())
    expect(labels).not.toContain('启用')
    expect(labels).not.toContain('禁用')
    expect(labels).toContain('删除')
    wrapper.unmount()
  })

  it('filters by the retired status', async () => {
    const { wrapper, router } = await mountView()
    await pick(wrapper, 'filter-status', '已退役')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith({ status: 'RETIRED', page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({ status: 'RETIRED' })
    wrapper.unmount()
  })

  it('reveals the second row with 更多筛选 and sends the last-report filter', async () => {
    const { wrapper, router } = await mountView()
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(false)

    await wrapper.find('[data-test="more-toggle"]').trigger('click')
    await settle()
    await pick(wrapper, 'filter-reported', '从未上报')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith({ reported: 'NEVER', page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({ reported: 'NEVER' })
    wrapper.unmount()
  })

  it('converts the creation date range to local day boundaries', async () => {
    const { wrapper, router } = await mountView()
    await wrapper.find('[data-test="more-toggle"]').trigger('click')
    await settle()
    const vm = wrapper.vm as unknown as { createdRange: [Date, Date] | null }
    vm.createdRange = [new Date(2026, 9, 1), new Date(2026, 9, 3)]
    await settle()
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()

    const from = new Date(2026, 9, 1).getTime()
    const to = new Date(2026, 9, 4).getTime()
    expect(deviceApi.list).toHaveBeenLastCalledWith({ createdFrom: from, createdTo: to, page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({ createdFrom: String(from), createdTo: String(to) })
    wrapper.unmount()
  })

  it('restores the filters from the route query on load', async () => {
    const from = new Date(2026, 9, 1).getTime()
    const to = new Date(2026, 9, 4).getTime()
    const { wrapper } = await mountView(`/devices?online=true&status=ENABLED&reported=STALE&keyword=%E7%94%B5%E8%A1%A8&createdFrom=${from}&createdTo=${to}`)

    expect(deviceApi.list).toHaveBeenCalledTimes(1)
    expect(deviceApi.list).toHaveBeenCalledWith({
      keyword: '电表',
      online: true,
      status: 'ENABLED',
      reported: 'STALE',
      createdFrom: from,
      createdTo: to,
      page: 1,
      size: 10,
    })
    expect(wrapper.find('.filter-bar .keyword input').element).toHaveProperty('value', '电表')
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="more-toggle"]').text()).toContain('2')
    wrapper.unmount()
  })

  it('applies /devices?online=true and ignores invalid query values', async () => {
    const { wrapper } = await mountView('/devices?online=true&status=bogus&createdFrom=x')
    expect(deviceApi.list).toHaveBeenCalledWith({ online: true, page: 1, size: 10 })
    expect(wrapper.find('[data-test="more-toggle"]').text()).not.toContain('(')
    wrapper.unmount()
  })

  it('reset clears every filter, the query and the badge, and shows the no-match empty state only when filtered', async () => {
    const { wrapper, router } = await mountView('/devices?online=true&reported=NEVER')
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(wrapper.find('.el-empty').text()).toContain('没有符合条件的设备')

    await wrapper.findAll('.filter-bar button').find((b) => b.text() === '重置')!.trigger('click')
    await settle()

    expect(deviceApi.list).toHaveBeenLastCalledWith({ page: 1, size: 10 })
    expect(router.currentRoute.value.query).toEqual({})
    expect(wrapper.find('[data-test="more-toggle"]').text()).not.toContain('(')
    expect(wrapper.find('.el-empty').text()).toContain('还没有设备')
    wrapper.unmount()
  })

  it('shows the applied hidden-filter count, not the edited one, and never collapses on edit', async () => {
    const { wrapper } = await mountView()
    const toggle = () => wrapper.find('[data-test="more-toggle"]')
    expect(toggle().text()).toContain('更多筛选')
    expect(toggle().text()).not.toContain('(')

    await toggle().trigger('click')
    await settle()
    const vm = wrapper.vm as unknown as { filters: { reported: string } }
    vm.filters.reported = 'RECENT'
    await settle()
    // 还没点查询：徽标不变，行保持展开
    expect(toggle().text()).not.toContain('(')
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(true)

    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(toggle().text()).toContain('(1)')
    wrapper.unmount()
  })

  it('collapses with the toggle when no applied hidden filter is active', async () => {
    const { wrapper } = await mountView()
    const toggle = () => wrapper.find('[data-test="more-toggle"]')
    await toggle().trigger('click')
    await settle()
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(true)
    await toggle().trigger('click')
    await settle()
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(false)
    wrapper.unmount()
  })

  it('disables the toggle while an applied hidden filter forces the row open, and keeps it open after reset', async () => {
    const { wrapper } = await mountView('/devices?reported=NEVER')
    const toggle = () => wrapper.find('[data-test="more-toggle"]')
    expect(toggle().attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(true)

    await wrapper.findAll('.filter-bar button').find((b) => b.text() === '重置')!.trigger('click')
    await settle()
    expect(toggle().attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-test="filter-reported"]').exists()).toBe(true)
    wrapper.unmount()
  })

  it('re-applies the filters when the route query changes while the page stays mounted', async () => {
    const { wrapper, router } = await mountView('/devices?online=true&reported=NEVER')
    expect(deviceApi.list).toHaveBeenCalledTimes(1)

    await router.push('/devices')
    await settle()

    expect(deviceApi.list).toHaveBeenCalledTimes(2)
    expect(deviceApi.list).toHaveBeenLastCalledWith({ page: 1, size: 10 })
    expect(wrapper.find('[data-test="more-toggle"]').text()).not.toContain('(')

    await router.push('/devices?status=DISABLED')
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith({ status: 'DISABLED', page: 1, size: 10 })
    wrapper.unmount()
  })

  it('does not load twice or loop when search() writes the query itself', async () => {
    const { wrapper } = await mountView()
    await wrapper.find('.filter-bar .keyword input').setValue('电表')
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(deviceApi.list).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('rewrites the URL to drop ignored invalid query values', async () => {
    const { wrapper, router } = await mountView('/devices?online=true&status=bogus&createdFrom=x')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ online: 'true' })
    expect(deviceApi.list).toHaveBeenCalledTimes(1)
    wrapper.unmount()
  })

  it('shows the failure state, not the previous rows, when a later query fails', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    const { wrapper } = await mountView()
    expect(wrapper.find('.el-table').text()).toContain('1号楼配电室 电表01')

    vi.mocked(deviceApi.list).mockRejectedValueOnce(new Error('在线状态暂不可用'))
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()

    expect(wrapper.find('.el-table').text()).not.toContain('1号楼配电室 电表01')
    expect(wrapper.find('.el-empty').text()).toContain('加载失败')
    wrapper.unmount()
  })

  it('shows the backend error through the existing error path when the online state is unavailable', async () => {
    const spy = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    vi.mocked(deviceApi.list).mockRejectedValueOnce(new Error('在线状态暂不可用'))
    const { wrapper } = await mountView('/devices?online=true')
    expect(spy).toHaveBeenCalledWith('在线状态暂不可用')
    wrapper.unmount()
  })

  it('hides the write actions from a viewer', async () => {
    const { wrapper } = await mountView('/devices', 'TENANT_VIEWER')

    expect(wrapper.findAll('.el-table button').map((b) => b.text())).toEqual(['详情'])
    const labels = wrapper.findAll('button').map((b) => b.text())
    expect(labels).toContain('刷新')
    expect(labels).not.toContain('新建设备')
    wrapper.unmount()
  })

  it('shows neutral empty-state text without create hints to a viewer, and the guide to an admin', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const viewer = await mountView('/devices', 'TENANT_VIEWER')
    expect(viewer.wrapper.find('.el-empty').text()).toContain('暂无设备')
    expect(viewer.wrapper.find('.el-empty').text()).not.toContain('新建')
    expect(viewer.wrapper.find('.el-empty').text()).not.toContain('创建')
    viewer.wrapper.unmount()

    const admin = await mountView('/devices', 'TENANT_ADMIN')
    expect(admin.wrapper.find('.el-empty').text()).toContain('还没有设备，先新建一台设备')
    admin.wrapper.unmount()
  })

  it('shows the protocol in use, the gateway behind it and what needs attention', async () => {
    vi.mocked(productApi.list).mockResolvedValue({
      items: [
        { productKey: 'pk1', name: '三相电表（演示）', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 1, deviceCount: 2, onlineCount: 1, createdAt: '2026-10-01T00:00:00Z' },
        { productKey: 'pk-gw', name: '配电房网关', description: null, codec: 'standard-json', nodeType: 'GATEWAY', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 0, deviceCount: 1, onlineCount: 1, createdAt: '2026-10-01T00:00:00Z' },
      ],
      total: 2, page: 1, size: 100,
    })
    vi.mocked(deviceApi.list).mockResolvedValue({
      items: [
        device({ deviceKey: 'a', name: '直连表', protocol: 'MQTT', productProtocol: 'HTTP' }),
        device({ deviceKey: 'b', name: '子表', gatewayKey: 'gw1', gatewayName: '1号网关', onlineVia: 'gateway:gw1', protocol: 'OPCUA', productProtocol: 'OPCUA' }),
        device({ deviceKey: 'gw1', name: '1号网关', productKey: 'pk-gw', protocol: null, productProtocol: 'MQTT' }),
        // 网关不在调用者范围内：gatewayKey 为空、hasGateway 为 true
        device({ deviceKey: 'c', name: '范围外网关的子表', gatewayKey: null, hasGateway: true }),
      ],
      total: 4, page: 1, size: 10,
    })
    const { wrapper } = await mountView()

    const cells = wrapper.findAll('[data-test="access-cell"]')
    expect(cells.map((c) => c.text().replace(/\s+/g, ' '))).toEqual(['MQTT 产品设置为 HTTP', 'OPC UA 经网关 1号网关', 'MQTT 还没连过', 'MQTT 经网关（无权查看）'])
    expect(cells[3].find('a').exists()).toBe(false)
    const link = cells[1].find('a')
    expect(link.exists()).toBe(true)
    expect(link.attributes('href')).toContain('/devices/gw1')
    wrapper.unmount()
  })

  it('sends the access filter and syncs it to the query', async () => {
    const { wrapper, router } = await mountView('/devices?access=GATEWAY')

    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ access: 'GATEWAY' }))
    expect(router.currentRoute.value.query).toEqual({ access: 'GATEWAY' })
    wrapper.unmount()
  })

  it('filters by protocol', async () => {
    const { wrapper, router } = await mountView('/devices?protocol=OPCUA')

    expect(deviceApi.list).toHaveBeenCalledWith(expect.objectContaining({ protocol: 'OPCUA' }))
    expect(router.currentRoute.value.query).toEqual({ protocol: 'OPCUA' })
    wrapper.unmount()
  })

  it('showsSiteSlashAssetColumn', async () => {
    vi.mocked(deviceApi.list).mockResolvedValue({
      items: [
        device({ siteCode: 's1', siteName: '西北光伏东区', assetCode: 'a1', assetName: '设备区' }),
        device({ deviceKey: 'dk2', siteCode: 's2', siteName: '默认站点', assetCode: null, assetName: null }),
      ],
      total: 2,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountView()
    const cells = wrapper.findAll('[data-test="org-cell"]').map((c) => c.text())
    expect(cells).toEqual(['西北光伏东区 / 设备区', '默认站点'])
    wrapper.unmount()
  })

  it('scopeFilterSyncedToQuery', async () => {
    const { wrapper, router } = await mountView('/devices?siteCode=s1')
    expect(deviceApi.list).toHaveBeenLastCalledWith(expect.objectContaining({ siteCode: 's1', page: 1, size: 10 }))
    const select = wrapper.findComponent(OrgTreeSelect)
    expect(select.props('levels')).toEqual(['SITE', 'ASSET'])
    expect(select.props('modelValue')).toEqual({ type: 'SITE', code: 's1' })

    select.vm.$emit('update:modelValue', { type: 'ASSET', code: 'a1' })
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(router.currentRoute.value.query).toEqual({ assetCode: 'a1' })
    const last = vi.mocked(deviceApi.list).mock.calls.at(-1)![0]
    expect(last).toEqual(expect.objectContaining({ assetCode: 'a1' }))
    expect(last).not.toHaveProperty('siteCode')

    // 清空后不带范围参数
    select.vm.$emit('update:modelValue', null)
    await wrapper.find('.filter-bar').trigger('submit')
    await settle()
    expect(router.currentRoute.value.query).toEqual({})
    wrapper.unmount()
  })

  it('ignores both scope codes when the query has a site and an asset', async () => {
    const { wrapper, router } = await mountView('/devices?siteCode=s1&assetCode=a1')
    await settle()
    expect(deviceApi.list).toHaveBeenLastCalledWith(expect.not.objectContaining({ siteCode: 's1' }))
    expect(router.currentRoute.value.query).toEqual({})
    wrapper.unmount()
  })

  describe('export CSV', () => {
    const file = { blob: new Blob(['a']), filename: '设备-20261216093000.csv', partial: false }

    it('exports with the applied filters, not unapplied edits', async () => {
      vi.mocked(exportDevices).mockResolvedValue(file)
      const { wrapper } = await mountView('/devices?online=true&siteCode=s1')
      // 筛选栏改了关键字但未点查询
      await wrapper.find('input[placeholder="名称或设备 Key"]').setValue('未应用')
      await wrapper.find('[data-test="device-export"]').trigger('click')
      await settle()
      expect(exportDevices).toHaveBeenCalledWith({ online: true, siteCode: 's1' })
      expect(downloadBlob).toHaveBeenCalledWith(file.blob, '设备-20261216093000.csv')
      wrapper.unmount()
    })

    it('rejects locally when the list total is over the limit', async () => {
      vi.mocked(deviceApi.list).mockResolvedValue({ items: [device()], total: 50_001, page: 1, size: 10 })
      const warn = vi.spyOn(ElMessage, 'warning')
      const { wrapper } = await mountView()
      await wrapper.find('[data-test="device-export"]').trigger('click')
      await settle()
      expect(exportDevices).not.toHaveBeenCalled()
      expect(warn).toHaveBeenCalledWith('超过导出上限（共 50,001 行，上限 50,000 行），请缩小范围')
      wrapper.unmount()
    })

    it('shows the busy state and ignores double clicks', async () => {
      let resolve: (f: typeof file) => void = () => {}
      vi.mocked(exportDevices).mockImplementation(() => new Promise((r) => (resolve = r)))
      const { wrapper } = await mountView()
      const button = wrapper.find('[data-test="device-export"]')
      await button.trigger('click')
      await settle()
      expect(button.text()).toBe('导出中…')
      expect(button.attributes('disabled')).toBeDefined()
      await button.trigger('click')
      expect(exportDevices).toHaveBeenCalledTimes(1)
      resolve(file)
      await settle()
      expect(button.text()).toBe('导出 CSV')
      wrapper.unmount()
    })

    it('shows the busy hint on 429 and the partial-presence warning', async () => {
      const config = { headers: new AxiosHeaders() }
      vi.mocked(exportDevices).mockRejectedValueOnce(new AxiosError('x', 'ERR', config, null, {
        status: 429, statusText: '', headers: {}, config, data: { code: 'EXPORT_BUSY', detail: 'busy' },
      }))
      const error = vi.spyOn(ElMessage, 'error')
      const warn = vi.spyOn(ElMessage, 'warning')
      const { wrapper } = await mountView()
      await wrapper.find('[data-test="device-export"]').trigger('click')
      await settle()
      expect(error).toHaveBeenCalledWith('导出任务较多，请稍后重试')
      expect(downloadBlob).not.toHaveBeenCalled()

      vi.mocked(exportDevices).mockResolvedValueOnce({ ...file, partial: true })
      await wrapper.find('[data-test="device-export"]').trigger('click')
      await settle()
      expect(downloadBlob).toHaveBeenCalled()
      expect(warn).toHaveBeenCalledWith('在线状态暂不可用，相关列为空')
      wrapper.unmount()
    })

    it('hides the export button without device.read', async () => {
      const router = createTestRouter()
      await router.push('/devices')
      await router.isReady()
      const wrapper = mount(DevicesView, {
        global: { plugins: [createTestPinia({ role: 'TENANT_VIEWER', authorizationEnforced: true, permissions: [] }), router, ElementPlus] },
        attachTo: document.body,
      })
      await settle()
      expect(wrapper.find('[data-test="device-export"]').exists()).toBe(false)
      wrapper.unmount()
    })
  })

  it('renders the page header, status filter and access column in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(deviceApi.list).mockResolvedValue({
      items: [device({ gatewayKey: 'gw1', gatewayName: 'GW 1' })],
      total: 1,
      page: 1,
      size: 10,
    })
    const { wrapper } = await mountView()

    expect(wrapper.find('.page-header h2').text()).toBe('Devices')
    const header = wrapper.find('.el-table__header').text()
    expect(header).toContain('Firmware version')
    expect(header).toContain('Last report')
    expect(wrapper.find('[data-test="access-cell"]').text()).toBe('MQTT Via gateway GW 1')
    const statusSelect = wrapper.findAllComponents({ name: 'ElSelect' }).find((s) => s.attributes('data-test') === 'filter-status')!
    const labels = statusSelect.findAllComponents({ name: 'ElOption' }).map((o) => o.props('label'))
    expect(labels).toEqual(['All', 'Enabled', 'Disabled', 'Retired'])
    wrapper.unmount()
  })
})

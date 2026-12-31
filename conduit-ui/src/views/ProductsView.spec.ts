/** ProductsView 组件测试：首屏请求第 1 页 10 条、「设备（在线/总数）」列、空状态引导新建、首次加载失败显示「加载失败」并可重试、行内按钮跳转到详情的标签、只读用户看不到新建/编辑/删除 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import ProductsView from './ProductsView.vue'
import { productApi } from '@/api/products'
import { codecApi } from '@/api/codecs'
import { setLocale } from '@/i18n'
import type { ProductView, Role } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/products', () => ({
  productApi: { list: vi.fn(), get: vi.fn(), create: vi.fn(), update: vi.fn(), remove: vi.fn() },
}))
vi.mock('@/api/codecs', () => ({ codecApi: { list: vi.fn() } }))

function product(patch: Partial<ProductView> = {}): ProductView {
  return {
    productKey: 'pk1',
    name: '三相电表（演示）',
    description: null,
    codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10,
    propertyCount: 7,
    deviceCount: 3,
    onlineCount: 2,
    createdAt: '2026-10-01T00:00:00Z',
    ...patch,
  }
}

describe('ProductsView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(productApi.list).mockResolvedValue({
      items: [product(), product({ productKey: 'pk2', name: '水表（演示）', deviceCount: 5, onlineCount: null })],
      total: 2,
      page: 1,
      size: 10,
    })
    vi.mocked(codecApi.list).mockResolvedValue([])
  })

  async function mountView(role: Role = 'TENANT_ADMIN') {
    const router = createTestRouter()
    await router.push('/products')
    await router.isReady()
    const wrapper = mount(ProductsView, {
      global: { plugins: [createTestPinia({ role }), router, ElementPlus] },
      attachTo: document.body,
    })
    await settle()
    return { wrapper, router }
  }

  it('requests the first page with 10 rows', async () => {
    const { wrapper } = await mountView()

    expect(productApi.list).toHaveBeenCalledWith(1, 10)
    wrapper.unmount()
  })

  it('shows online / total devices, with — when the online count is unknown', async () => {
    const { wrapper } = await mountView()

    const links = wrapper.findAll('.device-count')
    expect(links.map((l) => l.text())).toEqual(['2 / 3', '— / 5'])
    wrapper.unmount()
  })

  it('opens the devices tab of the product from the device count', async () => {
    const { wrapper, router } = await mountView()

    await wrapper.find('.device-count').trigger('click')
    await settle()

    expect(router.currentRoute.value.name).toBe('product-detail')
    expect(router.currentRoute.value.query).toEqual({ tab: 'devices' })
    wrapper.unmount()
  })

  it('guides to create the first product when the list is empty', async () => {
    vi.mocked(productApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 10 })
    const { wrapper } = await mountView()

    const empty = wrapper.find('.el-empty')
    expect(empty.text()).toContain('还没有产品')
    await empty.findAll('button').find((b) => b.text() === '新建产品')!.trigger('click')

    expect((wrapper.vm as unknown as { dialogVisible: boolean }).dialogVisible).toBe(true)
    wrapper.unmount()
  })

  it('shows a retryable failure state instead of the create guide when the first load fails', async () => {
    vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    vi.mocked(productApi.list).mockRejectedValueOnce(new Error('服务不可用'))
    const { wrapper } = await mountView()

    const empty = wrapper.find('.el-empty')
    expect(empty.text()).toContain('加载失败')
    expect(empty.text()).not.toContain('还没有产品')

    await empty.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await settle()

    expect(productApi.list).toHaveBeenCalledTimes(2)
    expect(wrapper.find('.el-table').text()).toContain('三相电表（演示）')
    wrapper.unmount()
  })

  it('opens the thing-model tab of the product from the 物模型 button', async () => {
    const { wrapper, router } = await mountView()

    const button = wrapper.findAll('button').find((b) => b.text() === '物模型')
    expect(button).toBeDefined()
    await button!.trigger('click')
    await settle()

    expect(router.currentRoute.value.name).toBe('product-detail')
    expect(router.currentRoute.value.params.productKey).toBe('pk1')
    expect(router.currentRoute.value.query).toEqual({ tab: 'model' })
    wrapper.unmount()
  })

  it('opens the basic tab from the 详情 button', async () => {
    const { wrapper, router } = await mountView()

    await wrapper.findAll('button').find((b) => b.text() === '详情')!.trigger('click')
    await settle()

    expect(router.currentRoute.value.name).toBe('product-detail')
    expect(router.currentRoute.value.query).toEqual({})
    wrapper.unmount()
  })

  it('hides the write actions from a viewer', async () => {
    const { wrapper } = await mountView('TENANT_VIEWER')

    const labels = wrapper.findAll('button').map((b) => b.text())
    expect(labels).toContain('详情')
    expect(labels).toContain('物模型')
    for (const hidden of ['新建产品', '编辑', '删除']) {
      expect(labels).not.toContain(hidden)
    }
    wrapper.unmount()
  })

  it('shows the node type tag in the list (V0.4-D)', async () => {
    vi.mocked(productApi.list).mockResolvedValue({
      items: [product({ nodeType: 'GATEWAY', name: '配电房网关' }), product({ productKey: 'pk2', nodeType: 'DIRECT' })],
      total: 2, page: 1, size: 10,
    })
    const { wrapper } = await mountView()

    const tags = wrapper.findAll('[data-test="node-type"]').map((t) => t.text())
    expect(tags).toEqual(['网关', '直连设备'])
    wrapper.unmount()
  })

  it('sends the HTTP offline time, defaulting to 10 minutes', async () => {
    vi.mocked(productApi.create).mockResolvedValue(product())
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { openCreate: () => void; form: { name: string; httpOfflineMinutes: number }; save: () => Promise<void> }

    vm.openCreate()
    vm.form.name = '水位计'
    await vm.save()
    expect(productApi.create).toHaveBeenLastCalledWith(expect.objectContaining({ httpOfflineMinutes: 10 }))

    vm.openCreate()
    vm.form.name = '水位计'
    vm.form.httpOfflineMinutes = 60
    await vm.save()
    expect(productApi.create).toHaveBeenLastCalledWith(expect.objectContaining({ httpOfflineMinutes: 60 }))
    wrapper.unmount()
  })

  it('picks the protocol from cards and shows only the settings it needs; gateways stay on MQTT', async () => {
    vi.mocked(productApi.create).mockResolvedValue(product())
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { openCreate: () => void; form: { name: string; nodeType: string }; save: () => Promise<void> }
    vm.openCreate()
    vm.form.name = '水位计'
    await settle()
    const find = (s: string) => document.querySelector<HTMLElement>(s)
    expect(find('[data-test="http-offline"]')).toBeNull()
    find('[data-test="protocol-HTTP"]')!.click()
    await settle()
    expect(find('[data-test="http-offline"]')).not.toBeNull()
    await vm.save()
    expect(productApi.create).toHaveBeenLastCalledWith(expect.objectContaining({ protocol: 'HTTP' }))
    vm.openCreate()
    vm.form.name = '网关'
    vm.form.nodeType = 'GATEWAY'
    await settle()
    expect(find('[data-test="protocol-gateway"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('creates a product with the chosen node type', async () => {
    vi.mocked(productApi.create).mockResolvedValue(product())
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { openCreate: () => void; form: { name: string; nodeType: string }; save: () => Promise<void> }

    vm.openCreate()
    vm.form.name = '配电房网关'
    vm.form.nodeType = 'GATEWAY'
    await vm.save()

    expect(productApi.create).toHaveBeenCalledWith(expect.objectContaining({ name: '配电房网关', nodeType: 'GATEWAY' }))
    wrapper.unmount()
  })

  it('makes the node type read-only with a hint once the product has devices', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { openEdit: (p: ProductView) => void }

    vm.openEdit(product({ deviceCount: 3, nodeType: 'DIRECT' }))
    await settle()

    const radios = [...document.body.querySelectorAll<HTMLInputElement>('[data-test="node-type-radio"] input')]
    expect(radios).toHaveLength(2)
    expect(radios.every((r) => r.disabled)).toBe(true)
    expect(document.body.textContent).toContain('已有设备的产品不能修改节点类型')
    wrapper.unmount()
  })

  it('keeps the node type editable while the product has no devices', async () => {
    const { wrapper } = await mountView()
    const vm = wrapper.vm as unknown as { openEdit: (p: ProductView) => void }

    vm.openEdit(product({ deviceCount: 0, nodeType: 'DIRECT' }))
    await settle()

    const radios = [...document.body.querySelectorAll<HTMLInputElement>('[data-test="node-type-radio"] input')]
    expect(radios.some((r) => r.disabled)).toBe(false)
    wrapper.unmount()
  })

  it('renders the page header and the column titles in English', async () => {
    setLocale('en', { persist: false })
    const { wrapper } = await mountView()

    expect(wrapper.find('.page-header h2').text()).toBe('Products')
    expect(wrapper.find('.el-table__header').text()).toContain('Node type')
    expect(wrapper.findAll('[data-test="node-type"]')[0]!.text()).toBe('Direct device')
    wrapper.unmount()
  })

  it('widens the device count column in English only', async () => {
    const width = (w: Awaited<ReturnType<typeof mountView>>['wrapper']) =>
      w.findAllComponents({ name: 'ElTableColumn' }).find((c) => c.props('label') === w.vm.$t('product.list.deviceCount'))?.props('width')
    setLocale('en', { persist: false })
    const en = (await mountView()).wrapper
    expect(width(en)).toBe(190)
    en.unmount()
    setLocale('zh-CN', { persist: false })
    const zh = (await mountView()).wrapper
    expect(width(zh)).toBe(150)
    zh.unmount()
  })
})

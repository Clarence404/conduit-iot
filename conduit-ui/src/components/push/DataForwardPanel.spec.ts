/** 数据转发标签（V0.7-B 第二批）：列表文案、三种方式的表单与校验、凭据处理、测试与停用、转发记录与重发、英文。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import DataForwardDialog from './DataForwardDialog.vue'
import DataForwardPanel from './DataForwardPanel.vue'
import { dataForwardApi, type DataForward, type ForwardBatch } from '@/api/dataForwards'
import { productApi } from '@/api/products'
import { thingModelApi } from '@/api/thingModel'
import type { ProductView, PropertyView } from '@/api/types'
import { setLocale } from '@/i18n'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'
import { clearPropertyCache } from '@/utils/deviceProperties'
import { isServerList } from '@/utils/push'

vi.mock('@/api/dataForwards', () => ({
  dataForwardApi: {
    list: vi.fn(),
    create: vi.fn(),
    update: vi.fn(),
    remove: vi.fn(),
    enable: vi.fn(),
    disable: vi.fn(),
    rotateSecret: vi.fn(),
    test: vi.fn(),
    stats: vi.fn(),
    batches: vi.fn(),
    batch: vi.fn(),
    resend: vi.fn(),
    resendFailed: vi.fn(),
  },
}))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn() } }))
vi.mock('@/api/thingModel', () => ({ thingModelApi: { list: vi.fn() } }))
vi.mock('@/components/org/OrgTreeSelect.vue', () => ({ default: { template: '<div data-test="scope" />' } }))
vi.mock('@/components/dashboard/WidgetChart.vue', () => ({ default: { template: '<div data-test="chart" />' } }))

enableAutoUnmount(afterEach)

function forward(patch: Partial<DataForward> = {}): DataForward {
  return {
    id: 1,
    name: '能源分析系统',
    type: 'HTTP',
    url: 'https://api.example.com/in?token=t0ken',
    hasAuthorization: false,
    servers: null,
    topic: null,
    tls: null,
    mechanism: null,
    username: null,
    hasPassword: false,
    productKey: 'pk',
    productName: '光伏逆变器',
    properties: ['pac', 'eday'],
    scope: { type: 'TENANT', code: null, name: null },
    enabled: true,
    health: 'NORMAL',
    lastError: null,
    lastHttpStatus: 200,
    lastResultAt: '2026-12-25T01:00:00Z',
    nextProbeAt: null,
    pending: 0,
    oldestPendingAt: null,
    sent: 412000,
    failed: 0,
    version: 3,
    createdByName: 'a',
    updatedByName: 'a',
    createdAt: '2026-12-25T00:00:00Z',
    updatedAt: '2026-12-25T00:00:00Z',
    ...patch,
  }
}
const kafka = (patch: Partial<DataForward> = {}) =>
  forward({ id: 2, name: '数据中台', type: 'KAFKA', url: null, servers: 'k1:9092,k2:9092', topic: 'iot-data', tls: true, mechanism: 'PLAIN', username: 'u', hasPassword: true, productKey: null, productName: null, properties: [], ...patch })

function batch(patch: Partial<ForwardBatch> = {}): ForwardBatch {
  return {
    id: 9,
    uid: 'u-9',
    records: 2,
    firstTs: '2026-12-25T01:00:00Z',
    lastTs: '2026-12-25T01:00:05Z',
    status: 'FAILED',
    available: true,
    attempts: 10,
    nextAttemptAt: null,
    error: 'TOPIC_NOT_FOUND',
    httpStatus: null,
    durationMs: 12,
    createdAt: '2026-12-25T01:00:06Z',
    finishedAt: '2026-12-25T02:00:00Z',
    ...patch,
  }
}

const plugins = () => [createTestPinia(), createTestRouter(), ElementPlus]
async function mountPanel() {
  const wrapper = mount(DataForwardPanel, { global: { plugins: plugins() }, attachTo: document.body })
  await settle()
  return wrapper
}
type Form = Record<string, unknown>
async function mountDialog(item: DataForward | null) {
  const wrapper = mount(DataForwardDialog, { props: { modelValue: true, forward: item }, global: { plugins: plugins() }, attachTo: document.body })
  await settle()
  return { wrapper, form: (wrapper.vm as unknown as { form: Form }).form }
}
const body = () => document.body.textContent ?? ''
const click = async (test: string) => {
  ;(document.body.querySelector(`[data-test="${test}"]`) as HTMLElement).click()
  await settle()
}
const created = () => vi.mocked(dataForwardApi.create).mock.lastCall![0]
const updated = () => vi.mocked(dataForwardApi.update).mock.lastCall![1]

describe('DataForwardPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    clearPropertyCache()
    document.body.innerHTML = ''
    vi.mocked(dataForwardApi.list).mockResolvedValue([forward()])
    vi.mocked(dataForwardApi.create).mockResolvedValue({ forward: forward(), secret: 'whsec_abc' })
    vi.mocked(dataForwardApi.update).mockResolvedValue(forward())
    vi.mocked(dataForwardApi.stats).mockResolvedValue([])
    vi.mocked(productApi.list).mockResolvedValue({ items: [{ productKey: 'pk', name: '光伏逆变器' } as ProductView], total: 1, page: 1, size: 100 })
    vi.mocked(thingModelApi.list).mockResolvedValue([{ identifier: 'pac', name: '有功功率' } as PropertyView])
  })
  afterEach(() => {
    vi.restoreAllMocks()
    setLocale('zh-CN', { persist: false })
  })

  it('shows target, data, health and counts', async () => {
    vi.mocked(dataForwardApi.list).mockResolvedValue([
      forward(),
      kafka({ health: 'ABNORMAL', lastError: 'TIMEOUT', pending: 13000, nextProbeAt: '2026-12-25T01:05:00Z', oldestPendingAt: '2026-12-25T00:05:00Z', sent: 86000, failed: 5 }),
    ])
    const text = (await mountPanel()).text()
    expect(text).toContain('api.example.com')
    expect(text).not.toContain('t0ken')
    for (const s of ['2 个测点', '全租户', '送达 412,000 条', 'k1:9092,k2:9092', 'iot-data', '全部产品', '异常', '积压 13,000 条', '对方超时未响应', '再试', '最早', '失败 5 条'])
      expect(text).toContain(s)
  })

  it('creates an HTTP forward and shows the secret once', async () => {
    const wrapper = await mountPanel()
    ;(wrapper.vm as unknown as { open: (f: null) => void }).open(null)
    await settle()
    await click('forward-save')
    expect(body()).toContain('名称须为 1～64 个字符')
    const form = (wrapper.findComponent(DataForwardDialog).vm as unknown as { form: Form }).form
    Object.assign(form, { name: '分析', url: 'https://api.example.com/in', productKey: 'pk', properties: ['pac'], servers: 'ignored:1' })
    await click('forward-save')
    expect(created()).toEqual({ name: '分析', type: 'HTTP', url: 'https://api.example.com/in', productKey: 'pk', properties: ['pac'], scope: { type: 'TENANT' } })
    expect(document.body.querySelector('[data-test="push-secret"]')?.textContent).toBe('whsec_abc')
  })

  it('validates and sends only the fields of the chosen type', async () => {
    const { form } = await mountDialog(null)
    expect(document.body.querySelector('.el-select__placeholder')?.textContent).toBe('全部产品')
    Object.assign(form, { name: 'k', type: 'KAFKA', servers: 'k1', topic: '' })
    await settle()
    await click('forward-save')
    expect(body()).toContain('服务器地址须为“主机:端口”')
    form.servers = 'k1:9092, k2:9092'
    await click('forward-save')
    expect(body()).toContain('请填写主题')
    Object.assign(form, { topic: 'iot-data', username: 'u', credential: ' p ' })
    await click('forward-save')
    expect(created()).toEqual({ name: 'k', type: 'KAFKA', servers: 'k1:9092, k2:9092', topic: 'iot-data', tls: true, username: 'u', mechanism: 'SCRAM-SHA-512', password: ' p ', scope: { type: 'TENANT' } })
    expect(isServerList('a:1,b:2', 1)).toBe(false)
    expect(isServerList('[::1]:1883', 1)).toBe(true)
    expect(isServerList('a:70000', 1)).toBe(false)
  })

  it('keeps, replaces or clears the stored password', async () => {
    const { wrapper, form } = await mountDialog(kafka())
    await click('forward-save')
    expect(updated()).toMatchObject({ expectedVersion: 3, username: 'u', mechanism: 'PLAIN' })
    expect(updated()).not.toHaveProperty('password')
    await wrapper.setProps({ modelValue: true })
    form.credentialMode = 'replace'
    await click('forward-save')
    expect(body()).toContain('请填写新密码')
    form.username = ''
    await click('forward-save')
    expect(updated()).toMatchObject({ password: '' })
    expect(updated()).not.toHaveProperty('username')
  })

  it('offers the properties of the chosen product', async () => {
    const { form } = await mountDialog(forward({ properties: ['pac', 'gone'] }))
    expect(thingModelApi.list).toHaveBeenCalledWith('pk')
    const options = Array.from(document.body.querySelectorAll('.el-select-dropdown__item')).map((e) => e.textContent)
    expect(options).toEqual(expect.arrayContaining(['有功功率（pac）', 'gone']))
    expect(form.properties).toEqual(['pac', 'gone'])
    expect(document.body.querySelector('[data-test="forward-type"]')?.querySelector('input')?.disabled).toBe(true)
  })

  it('reports the test result and confirms before disabling', async () => {
    const error = vi.spyOn(ElMessage, 'error')
    vi.mocked(dataForwardApi.test).mockResolvedValue({ ok: false, httpStatus: null, error: 'AUTH_FAILED', durationMs: 1 })
    const wrapper = await mountPanel()
    await click('forward-test')
    expect(error).toHaveBeenCalledWith('测试失败：账号或密码错误')
    const confirm = vi.spyOn(ElMessageBox, 'confirm').mockRejectedValueOnce('cancel')
    wrapper.findComponent({ name: 'ElDropdown' }).vm.$emit('command', 'disable')
    await settle()
    expect(confirm.mock.calls[0][0]).toContain('积压的数据会清空')
    expect(dataForwardApi.disable).not.toHaveBeenCalled()
  })

  it('lists batches, shows data and resends only those still available', async () => {
    vi.mocked(dataForwardApi.stats).mockResolvedValue([{ hour: '2026-12-25T01:00:00Z', sent: 5, failed: 2 }])
    vi.mocked(dataForwardApi.batches).mockResolvedValue({
      items: [batch(), batch({ id: 8, available: false, error: 'BACKLOG' }), batch({ id: 7, status: 'SENT', available: false, error: null })],
      total: 3,
      page: 1,
      size: 20,
    })
    vi.mocked(dataForwardApi.batch).mockResolvedValue({ batch: batch(), records: Array.from({ length: 101 }, (_, i) => ({ ts: i })) })
    vi.mocked(dataForwardApi.resend).mockResolvedValue(batch({ status: 'PENDING' }))
    await mountPanel()
    await click('forward-records')
    expect(document.body.querySelector('[data-test="forward-chart"]')).not.toBeNull()
    for (const s of ['对方没有这个主题', '数据已清理', '积压超过空间上限']) expect(body()).toContain(s)
    expect(document.body.querySelectorAll('[data-test="forward-resend"]')).toHaveLength(1)
    const icons = document.body.querySelectorAll('.el-drawer .el-table__expand-icon')
    ;(icons[0] as HTMLElement).click()
    ;(icons[2] as HTMLElement).click()
    await settle()
    expect(body()).toContain('共 101 条，只显示前 100 条')
    expect(body()).toContain('送达后不保留数据')
    expect(dataForwardApi.batch).toHaveBeenCalledTimes(1)
    await click('forward-resend')
    expect(dataForwardApi.resend).toHaveBeenCalledWith(1, 9)
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(dataForwardApi.list).mockResolvedValue([kafka({ name: 'Kafka', health: 'FAILING', lastError: 'REJECTED', pending: 3, failed: 1 })])
    vi.mocked(dataForwardApi.batches).mockResolvedValue({ items: [batch()], total: 1, page: 1, size: 20 })
    vi.mocked(productApi.list).mockResolvedValue({ items: [], total: 0, page: 1, size: 100 })
    await mountPanel()
    await click('forward-records')
    await click('forward-edit')
    expect(body()).toContain('Rejected by the receiver')
    expect(body()).toContain('SCRAM-SHA-512')
    expect(body()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})

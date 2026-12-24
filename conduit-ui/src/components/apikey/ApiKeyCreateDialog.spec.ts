/**
 * ApiKeyCreateDialog 组件测试（V0.7-A spec 11）：限流上限取列表的 maxRateLimit；有效期五个选项、缺省 1 年、「不过期」提交 null；
 * 访问级别两条说明；成功后切到结果视图（只读输入框含完整密钥、复制、只显示一次的警告），关闭前确认并清空密钥；
 * 接口错误停留在表单并显示按错误码的中文文案。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import ApiKeyCreateDialog from './ApiKeyCreateDialog.vue'
import { createApiKey } from '@/api/apiKeys'
import { createPlatformApiKey } from '@/api/platformApiKeys'
import { copyText } from '@/utils/clipboard'
import { settle } from '@/test/viewTestUtils'
import { apiKey, httpError } from '@/views/apiKeyTestData'
import { setLocale } from '@/i18n'

vi.mock('@/api/apiKeys', () => ({ createApiKey: vi.fn() }))
vi.mock('@/api/platformApiKeys', () => ({ createPlatformApiKey: vi.fn() }))
vi.mock('@/utils/clipboard', () => ({ copyText: vi.fn().mockResolvedValue(true) }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

type Vm = {
  form: { name: string; access: 'FULL' | 'READ_ONLY'; rateLimit: number; expires: number | 'never' }
  error: string
  token: string
  submit(): Promise<void>
  requestClose(): Promise<void>
}

const TOKEN = 'cdk_abcdefghijk2_' + 'x'.repeat(43)
const mounted: VueWrapper[] = []

function mountDialog(maxRateLimit = 200) {
  const wrapper = mount(ApiKeyCreateDialog, {
    props: { modelValue: true, maxRateLimit },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

describe('ApiKeyCreateDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(createApiKey).mockResolvedValue({ key: apiKey(), token: TOKEN })
  })
  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
  })

  it('creates platform keys with 7/30/60/90 days, 30 by default, and never without expiry', async () => {
    vi.mocked(createPlatformApiKey).mockResolvedValue({ key: apiKey(), token: 'cdp_x' })
    const wrapper = mount(ApiKeyCreateDialog, {
      props: { modelValue: true, maxRateLimit: 50, platform: true },
      global: { plugins: [ElementPlus] },
      attachTo: document.body,
    })
    mounted.push(wrapper)
    await settle()
    expect(wrapper.findAll('[data-test="expires"] .el-radio-button').map((b) => b.text())).toEqual(['7 天', '30 天', '60 天', '90 天'])
    expect(wrapper.find('[data-test="full-hint"]').text()).toContain('不能停用、启用、删除或进入租户')
    const vm = wrapper.vm as unknown as Vm
    vm.form.name = '巡检脚本'
    await vm.submit()
    expect(createPlatformApiKey).toHaveBeenCalledWith({ name: '巡检脚本', access: 'READ_ONLY', rateLimit: 10, expiresInDays: 30 })
    expect(createApiKey).not.toHaveBeenCalled()
    expect(vm.token).toBe('cdp_x')
  })

  it('caps the rate limit at maxRateLimit from the list', async () => {
    const { wrapper } = mountDialog(50)
    await settle()
    const input = wrapper.find('[data-test="rate-limit"] input')
    expect(input.attributes('aria-valuemax') ?? input.attributes('max')).toBe('50')
    expect((wrapper.vm as unknown as Vm).form.rateLimit).toBe(20)
    const small = mountDialog(5)
    expect(small.vm.form.rateLimit).toBe(5)
  })

  it('offers five validity options, defaults to one year and sends null for 不过期', async () => {
    const { wrapper, vm } = mountDialog()
    await settle()
    const labels = wrapper.findAll('[data-test="expires"] .el-radio-button').map((r) => r.text())
    expect(labels).toEqual(['30 天', '90 天', '1 年', '2 年', '不过期'])
    expect(vm.form.expires).toBe(365)

    vm.form.name = ' 数据集成 '
    await vm.submit()
    expect(createApiKey).toHaveBeenLastCalledWith({ name: '数据集成', access: 'READ_ONLY', rateLimit: 20, expiresInDays: 365 })
  })

  it('sends expiresInDays null when 不过期 is chosen', async () => {
    const { vm } = mountDialog()
    vm.form.name = '永久'
    vm.form.access = 'FULL'
    vm.form.expires = 'never'
    await vm.submit()
    expect(createApiKey).toHaveBeenLastCalledWith({ name: '永久', access: 'FULL', rateLimit: 20, expiresInDays: null })
  })

  it('explains both access levels', async () => {
    const { wrapper } = mountDialog()
    await settle()
    expect(wrapper.text()).toContain('同用户权限：可做你在界面上能做的业务操作')
    expect(wrapper.text()).toContain('只读：只能查询')
  })

  it('validates the name before calling the server', async () => {
    const { vm } = mountDialog()
    vm.form.name = '   '
    await vm.submit()
    expect(vm.error).toBe('请输入名称')
    vm.form.name = 'a'.repeat(65)
    await vm.submit()
    expect(vm.error).toBe('名称最多 64 个字符')
    vm.form.name = 'a\u0007b'
    await vm.submit()
    expect(vm.error).toBe('名称不能包含控制字符')
    expect(createApiKey).not.toHaveBeenCalled()
  })

  it('shows the full key once with copy and a warning, and confirms before closing', async () => {
    const { wrapper, vm } = mountDialog()
    vm.form.name = '数据集成'
    await vm.submit()
    await settle()
    expect(wrapper.emitted('created')?.[0]).toEqual([apiKey()])
    const input = wrapper.find('[data-test="token"] input')
    expect((input.element as HTMLInputElement).value).toBe(TOKEN)
    expect(input.attributes('readonly')).toBeDefined()
    expect(wrapper.text()).toContain('密钥只显示这一次，关闭后无法再查看，请立即保存到安全位置')
    expect(wrapper.find('[data-test="name"]').exists()).toBe(false)

    await wrapper.find('[data-test="copy"]').trigger('click')
    await settle()
    expect(copyText).toHaveBeenCalledWith(TOKEN)

    await wrapper.find('[data-test="close"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalled()
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
    expect(vm.token).toBe('')
  })

  it('keeps the key when closing is cancelled', async () => {
    const { wrapper, vm } = mountDialog()
    vm.form.name = '数据集成'
    await vm.submit()
    vi.mocked(ElMessageBox.confirm).mockRejectedValueOnce('cancel')
    await vm.requestClose()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    expect(vm.token).toBe(TOKEN)
  })

  it.each([
    [httpError(409, { code: 'API_KEY_NAME_EXISTS', detail: '已有同名的密钥' }), '已有同名的密钥'],
    [httpError(400, { code: 'INVALID_REQUEST', path: 'rateLimit', detail: '每秒请求数须为 1～200' }), '限流：每秒请求数须为 1～200'],
    [httpError(400, { code: 'UNKNOWN_FIELD', detail: '未知字段: x' }), '未知字段: x'],
    [httpError(500, { detail: 'raw' }), '服务暂时不可用，请稍后重试'],
  ])('stays on the form and shows the mapped message on failure', async (err, message) => {
    vi.mocked(createApiKey).mockRejectedValue(err)
    const { wrapper, vm } = mountDialog()
    vm.form.name = '数据集成'
    await vm.submit()
    await settle()
    expect(vm.token).toBe('')
    expect(vm.error).toBe(message)
    expect(wrapper.find('[data-test="form-error"]').text()).toContain(message)
    expect(wrapper.find('[data-test="name"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('raw')
    expect(wrapper.emitted('created')).toBeUndefined()
  })

  it('renders and validates in English', async () => {
    document.body.innerHTML = ''
    setLocale('en', { persist: false })
    const { wrapper, vm } = mountDialog()
    await vm.submit()
    expect(vm.error).toBe('Enter a name')
    const text = document.body.textContent ?? ''
    expect(text).toContain('Create API key')
    expect(text).toContain('Never expires')
    expect(text).toContain('req/s (max 200)')
    expect(text).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})

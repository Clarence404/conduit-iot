/** 配置导入导出页（V0.7-C）：导出参数、选文件自动预览、有问题的排最前、改选项重新预览、带摘要导入、预览过期自动重来、坏文件、英文、菜单与路由权限。 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { enableAutoUnmount, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import ConfigTransferView from './ConfigTransferView.vue'
import { configTransferApi, type ConfigItem, type ImportResult } from '@/api/configTransfer'
import { setLocale } from '@/i18n'
import { menuGroupsFor } from '@/layouts/menu'
import { accessRedirect } from '@/router/access'
import { ROUTE_META } from '@/router/meta'
import type { UserView } from '@/api/types'
import { createTestPinia, createTestRouter, settle } from '@/test/viewTestUtils'

vi.mock('@/api/configTransfer', async (original) => ({
  ...(await original<typeof import('@/api/configTransfer')>()),
  configTransferApi: { export: vi.fn(), preview: vi.fn(), apply: vi.fn() },
}))
vi.mock('@/api/products', () => ({ productApi: { list: vi.fn().mockResolvedValue({ items: [{ productKey: 'pk1', name: '温控器' }], total: 1 }) } }))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn() }))

enableAutoUnmount(afterEach)

function item(patch: Partial<ConfigItem>): ConfigItem {
  return { type: 'PRODUCT', key: 'pk1', name: '温控器', action: 'CREATE', code: null, problems: [], notes: [], ...patch }
}

function result(items: ConfigItem[], patch: Partial<ImportResult> = {}): ImportResult {
  const counts = { PROBLEM: 0, CREATE: 0, UPDATE: 0, SKIP: 0, UNCHANGED: 0 }
  items.forEach((i) => counts[i.action]++)
  return { applied: false, digest: 'd1', sourceTenant: '华东电力运维', exportedAt: '2026-12-25T06:00:00Z', counts, items, ...patch }
}

const ITEMS = [
  item({ notes: ['产品 Key 已被占用'] }),
  item({ type: 'DASHBOARD', key: null, name: '大屏', action: 'PROBLEM', code: 'SITE_NOT_FOUND', problems: [{ field: 'temp', message: '站点不存在' }] }),
  item({ type: 'SITE', key: 's-1', name: '一号站', action: 'UNCHANGED' }),
]

async function open(): Promise<VueWrapper> {
  const router = createTestRouter()
  await router.push('/config-transfer')
  const wrapper = mount(ConfigTransferView, { global: { plugins: [ElementPlus, createTestPinia(), router] }, attachTo: document.body })
  await settle()
  return wrapper
}

async function choose(wrapper: VueWrapper, text = '{"format":"conduit-config"}'): Promise<void> {
  const input = wrapper.find('[data-test="config-file"]')
  Object.defineProperty(input.element, 'files', { value: [{ name: 'a.json', size: text.length, text: () => Promise.resolve(text) }], configurable: true })
  await input.trigger('change')
  await settle()
}

describe('ConfigTransferView', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(configTransferApi.preview).mockResolvedValue(result(ITEMS))
    vi.spyOn(ElMessageBox, 'confirm').mockResolvedValue('confirm' as never)
  })
  afterEach(() => {
    setLocale('zh-CN', { persist: false })
    document.body.innerHTML = ''
  })

  it('exports the selected sections', async () => {
    vi.mocked(configTransferApi.export).mockResolvedValue({ blob: new Blob(), filename: 'x.json', partial: false })
    const wrapper = await open()
    await wrapper.find('[data-test="config-sections"] input[value="ROLES"]').setValue(false)
    await wrapper.find('[data-test="config-export"]').trigger('click')
    expect(configTransferApi.export).toHaveBeenCalledWith(['ORGANIZATION', 'PRODUCTS', 'ALARM_RULES', 'DASHBOARDS', 'REPORT_SCHEDULES'], [])
  })

  it('previews on choosing a file, problems first, then applies with the digest', async () => {
    const wrapper = await open()
    await choose(wrapper)
    expect(configTransferApi.preview).toHaveBeenCalledWith({ file: { format: 'conduit-config' }, mode: 'KEEP', enableRules: false })
    const rows = wrapper.findAll('.el-table__body tr').map((r) => r.text())
    expect(rows[0]).toContain('大屏')
    expect(rows[0]).toContain('temp: 站点不存在')
    expect(rows[1]).toContain('产品 Key 已被占用')
    expect(wrapper.text()).toContain('来自：华东电力运维')
    vi.mocked(configTransferApi.apply).mockResolvedValue(result(ITEMS, { applied: true }))
    await wrapper.find('[data-test="config-apply"]').trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0][0]).toContain('新建 1 项')
    expect(configTransferApi.apply).toHaveBeenCalledWith({ file: { format: 'conduit-config' }, mode: 'KEEP', enableRules: false }, 'd1')
    expect(wrapper.text()).toContain('导入完成，共 1 项')
    expect(wrapper.find('[data-test="config-apply"]').exists()).toBe(false)
  })

  it('runs one preview at a time and drops the outdated answer', async () => {
    const wrapper = await open()
    let finishFirst: (r: ImportResult) => void = () => undefined
    vi.mocked(configTransferApi.preview).mockImplementationOnce(() => new Promise((r) => (finishFirst = r)))
    await choose(wrapper)
    vi.mocked(configTransferApi.preview).mockResolvedValue(result([item({ name: '新结果', action: 'UPDATE' })]))
    await wrapper.find('[data-test="config-mode"] input[value="OVERWRITE"]').setValue(true)
    await wrapper.find('[data-test="config-enable-rules"] input').setValue(true)
    await settle()
    expect(configTransferApi.preview).toHaveBeenCalledTimes(1)
    finishFirst(result([item({ name: '旧结果' })]))
    await settle()
    expect(configTransferApi.preview).toHaveBeenCalledTimes(2)
    expect(vi.mocked(configTransferApi.preview).mock.lastCall?.[0]).toMatchObject({ mode: 'OVERWRITE', enableRules: true })
    expect(wrapper.text()).toContain('新结果')
    expect(wrapper.text()).not.toContain('旧结果')
  })

  it('keeps the file chosen last even when an earlier one is read later', async () => {
    const wrapper = await open()
    const input = wrapper.find('[data-test="config-file"]')
    let finishSlow: (text: string) => void = () => undefined
    const pick = async (text: () => Promise<string>) => {
      Object.defineProperty(input.element, 'files', { value: [{ name: 'a.json', size: 1, text }], configurable: true })
      await input.trigger('change')
      await settle()
    }
    await pick(() => new Promise((r) => (finishSlow = r)))
    await pick(() => Promise.resolve('{"n":2}'))
    finishSlow('{"n":1}')
    await settle()
    expect(vi.mocked(configTransferApi.preview).mock.calls.map((c) => c[0].file)).toEqual([{ n: 2 }])
  })

  it('does not preview while importing when the language changes', async () => {
    const wrapper = await open()
    await choose(wrapper)
    let finish: (r: ImportResult) => void = () => undefined
    vi.mocked(configTransferApi.apply).mockImplementation(() => new Promise((r) => (finish = r)))
    await wrapper.find('[data-test="config-apply"]').trigger('click')
    await settle()
    setLocale('en', { persist: false })
    await settle()
    finish(result(ITEMS, { applied: true }))
    await settle()
    expect(configTransferApi.preview).toHaveBeenCalledTimes(1)
    expect(wrapper.text()).toContain('Import finished')
  })

  it('previews again when the preview is stale', async () => {
    const config = { headers: new AxiosHeaders() }
    vi.mocked(configTransferApi.apply).mockRejectedValue(new AxiosError('x', 'E', config, null, {
      status: 409, statusText: '', headers: {}, config, data: { code: 'CONFIG_PREVIEW_STALE', detail: '预览之后配置有变化，请重新预览' },
    }))
    const error = vi.spyOn(ElMessage, 'error')
    const wrapper = await open()
    await choose(wrapper)
    await wrapper.find('[data-test="config-apply"]').trigger('click')
    await settle()
    expect(error).toHaveBeenCalledWith('预览之后配置有变化，请重新预览')
    expect(configTransferApi.preview).toHaveBeenCalledTimes(2)
  })

  it('rejects a file that is not JSON and disables import when nothing would change', async () => {
    const wrapper = await open()
    await choose(wrapper, 'a,b')
    expect(wrapper.find('[data-test="config-error"]').text()).toContain('不是平台导出的配置文件')
    expect(configTransferApi.preview).not.toHaveBeenCalled()
    vi.mocked(configTransferApi.preview).mockResolvedValue(result([ITEMS[2]]))
    await choose(wrapper)
    expect(wrapper.find('[data-test="config-apply"]').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('没有需要导入的')
  })

  it('renders in English and fetches the server texts again', async () => {
    const wrapper = await open()
    await choose(wrapper)
    setLocale('en', { persist: false })
    await settle()
    expect(wrapper.text()).toContain('Import (1)')
    expect(configTransferApi.preview).toHaveBeenCalledTimes(2)
  })

  it('shows the menu and allows the route only with tenant level config.transfer', () => {
    const p = { isPlatformAdmin: false, isImpersonating: false, canWrite: true, canManageUsers: true }
    const paths = (allowed: boolean) => menuGroupsFor(p, false, false, false, false, false, false, allowed).flatMap((g) => g.items.map((i) => i.path))
    expect(paths(true)).toContain('/config-transfer')
    expect(paths(false)).not.toContain('/config-transfer')
    const to = { name: 'config-transfer', path: '/config-transfer', meta: ROUTE_META['config-transfer'] } as never
    const user = (role: string) => ({ username: 'u', role, tenantId: 1 }) as unknown as UserView
    expect(accessRedirect(to, user('TENANT_ADMIN'))).toBeNull()
    expect(accessRedirect(to, user('TENANT_VIEWER'))).toEqual({ name: 'home' })
  })
})

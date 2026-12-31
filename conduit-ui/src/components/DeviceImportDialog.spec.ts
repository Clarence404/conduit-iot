/**
 * DeviceImportDialog 组件测试（V0.4-B spec 3）：选文件后自动预览、错误表格的行号与列、有错时「导入」禁用、
 * 提交成功后自动下载一次密钥 CSV 并可「再次下载」、关闭前提示密钥只显示这一次、模板含表头与两行中文示例、请求级错误显示中文、
 * 提交时 409 DEVICE_KEY_CONFLICT 提示重新预览且不显示结果。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import DeviceImportDialog from './DeviceImportDialog.vue'
import { deviceImportApi } from '@/api/deviceImports'
import { downloadText } from '@/utils/download'
import type { ImportPreview, ProductView } from '@/api/types'
import { setLocale } from '@/i18n'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/deviceImports', () => ({ deviceImportApi: { preview: vi.fn(), commit: vi.fn() } }))
vi.mock('@/utils/download', () => ({ downloadText: vi.fn(), downloadJson: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return { ...actual, ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') } }
})

const products: ProductView[] = [
  { productKey: 'pk1', name: '光伏逆变器', description: null, codec: 'standard-json', nodeType: 'DIRECT', protocol: 'MQTT', httpOfflineMinutes: 10, propertyCount: 2, deviceCount: 10, onlineCount: 8, createdAt: '2026-12-01T00:00:00Z' },
]

const okPreview: ImportPreview = {
  total: 2,
  valid: 2,
  errors: [],
  preview: [
    { row: 2, name: '东区1号阵列 逆变器01', siteCode: 'demo-site-1', assetCode: null, deviceKey: 'xb-imp-001' },
    { row: 3, name: '东区1号阵列 逆变器02', siteCode: null, assetCode: null, deviceKey: null },
  ],
}

function apiError(status: number, data: Record<string, unknown>) {
  return new AxiosError('x', 'ERR', undefined, undefined, {
    status,
    data,
    statusText: '',
    headers: {},
    config: { headers: new AxiosHeaders() },
  })
}

async function mountDialog() {
  const wrapper = mount(DeviceImportDialog, {
    props: { modelValue: true, products, defaultProductKey: 'pk1' },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

/** 在文件选择框里选中一个 CSV 文件并触发 change */
async function chooseFile(wrapper: VueWrapper, content = 'name\n东区1号阵列 逆变器01\n') {
  const input = wrapper.find('input[type="file"]')
  const file = new File([content], 'devices.csv', { type: 'text/csv' })
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
  await settle()
  return file
}

function importButton(wrapper: VueWrapper) {
  return wrapper.find('[data-test="import-submit"]')
}

describe('DeviceImportDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(deviceImportApi.preview).mockResolvedValue(okPreview)
  })
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('previews automatically after a file is chosen and enables 导入 N 台', async () => {
    const wrapper = await mountDialog()
    expect(importButton(wrapper).exists()).toBe(true)
    expect(importButton(wrapper).attributes('disabled')).toBeDefined()

    const file = await chooseFile(wrapper)

    expect(deviceImportApi.preview).toHaveBeenCalledWith('pk1', file)
    expect(wrapper.find('[data-test="import-summary"]').text()).toContain('共 2 行，2 行合格')
    expect(wrapper.find('[data-test="import-preview"]').text()).toContain('东区1号阵列 逆变器01')
    expect(importButton(wrapper).text()).toBe('导入 2 台')
    expect(importButton(wrapper).attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('lists row errors with line number and column and disables 导入', async () => {
    vi.mocked(deviceImportApi.preview).mockResolvedValue({
      total: 2,
      valid: 1,
      errors: [{ row: 3, column: 'assetCode', message: '资产不存在或不属于该站点' }],
      preview: okPreview.preview,
    })
    const wrapper = await mountDialog()
    await chooseFile(wrapper)

    const errors = wrapper.find('[data-test="import-errors"]')
    expect(errors.text()).toContain('3')
    expect(errors.text()).toContain('assetCode')
    expect(errors.text()).toContain('资产不存在或不属于该站点')
    expect(importButton(wrapper).attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('shows request-level errors such as an unknown column in Chinese', async () => {
    vi.mocked(deviceImportApi.preview).mockRejectedValue(apiError(400, { code: 'UNKNOWN_COLUMN', detail: '未知的列：nmae' }))
    const wrapper = await mountDialog()
    await chooseFile(wrapper)

    expect(wrapper.find('[data-test="import-error"]').text()).toContain('未知的列：nmae')
    expect(importButton(wrapper).attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('downloads the keys once after a successful import and offers 再次下载', async () => {
    vi.mocked(deviceImportApi.commit).mockResolvedValue({
      created: 2,
      devices: [
        { deviceKey: 'xb-imp-001', name: '东区1号阵列 逆变器01', siteCode: 'demo-site-1', assetCode: null, deviceSecret: 'a'.repeat(32) },
        { deviceKey: 'k2', name: '东区1号阵列 逆变器02', siteCode: 'default', assetCode: null, deviceSecret: 'b'.repeat(32) },
      ],
    })
    const wrapper = await mountDialog()
    const file = await chooseFile(wrapper)
    await importButton(wrapper).trigger('click')
    await settle()

    expect(deviceImportApi.commit).toHaveBeenCalledWith('pk1', file)
    expect(wrapper.emitted('imported')).toHaveLength(1)
    expect(downloadText).toHaveBeenCalledTimes(1)
    const [filename, text] = vi.mocked(downloadText).mock.calls[0]!
    expect(filename).toMatch(/^设备密钥-光伏逆变器-\d{14}\.csv$/)
    expect(text).toContain('xb-imp-001')
    expect(text).toContain('a'.repeat(32))
    expect(wrapper.find('[data-test="import-result"]').text()).toContain('已导入 2 台设备')

    await wrapper.find('[data-test="download-again"]').trigger('click')
    expect(downloadText).toHaveBeenCalledTimes(2)
    wrapper.unmount()
  })

  it('shows the row errors returned by IMPORT_INVALID on submit and creates nothing', async () => {
    vi.mocked(deviceImportApi.commit).mockRejectedValue(
      apiError(400, { code: 'IMPORT_INVALID', detail: 'CSV 中有 1 处错误', errors: [{ row: 2, column: 'deviceKey', message: '设备 Key 已被占用' }] }),
    )
    const wrapper = await mountDialog()
    await chooseFile(wrapper)
    await importButton(wrapper).trigger('click')
    await settle()

    expect(wrapper.find('[data-test="import-errors"]').text()).toContain('设备 Key 已被占用')
    expect(downloadText).not.toHaveBeenCalled()
    expect(wrapper.emitted('imported')).toBeUndefined()
    wrapper.unmount()
  })

  it('shows the conflict prompt on DEVICE_KEY_CONFLICT and stays open without showing secrets', async () => {
    vi.mocked(deviceImportApi.commit).mockRejectedValue(
      apiError(409, { code: 'DEVICE_KEY_CONFLICT', detail: '设备 Key 已被占用，整批未创建' }),
    )
    const wrapper = await mountDialog()
    await chooseFile(wrapper)
    await importButton(wrapper).trigger('click')
    await settle()

    const error = wrapper.find('[data-test="import-error"]').text()
    expect(error).toContain('设备 Key 已被占用，整批未创建')
    expect(error).toContain('请重新选择文件预览')
    expect(wrapper.find('[data-test="import-result"]').exists()).toBe(false)
    expect(importButton(wrapper).attributes('disabled')).toBeDefined()
    expect(downloadText).not.toHaveBeenCalled()
    expect(wrapper.emitted('imported')).toBeUndefined()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    wrapper.unmount()
  })

  it('asks before closing once the keys have been shown', async () => {
    vi.mocked(deviceImportApi.commit).mockResolvedValue({
      created: 1,
      devices: [{ deviceKey: 'k1', name: '甲', siteCode: 'default', assetCode: null, deviceSecret: 's' }],
    })
    const wrapper = await mountDialog()
    await chooseFile(wrapper)
    await importButton(wrapper).trigger('click')
    await settle()

    await wrapper.find('[data-test="import-done"]').trigger('click')
    await settle()
    expect(ElMessageBox.confirm).toHaveBeenCalledWith(
      expect.stringContaining('密钥只显示这一次，关闭后无法再查看'),
      expect.any(String),
      expect.anything(),
    )
    expect(wrapper.emitted('update:modelValue')?.at(-1)).toEqual([false])
    wrapper.unmount()
  })

  it('downloads a template with the header and two Chinese example rows', async () => {
    const wrapper = await mountDialog()
    await wrapper.find('[data-test="download-template"]').trigger('click')

    const [filename, text] = vi.mocked(downloadText).mock.calls[0]!
    expect(filename).toBe('设备导入模板.csv')
    const lines = (text as string).replace(/^﻿/, '').trim().split('\r\n')
    expect(lines[0]).toBe('name,siteCode,assetCode,deviceKey,gatewayKey')
    expect(lines).toHaveLength(3)
    wrapper.unmount()
  })

  it('renders in English and shows row error messages exactly as the server sends them', async () => {
    setLocale('en', { persist: false })
    vi.mocked(deviceImportApi.preview).mockResolvedValue({
      total: 2,
      valid: 1,
      errors: [{ row: 3, column: 'assetCode', message: 'Asset not found or not in this site' }],
      preview: okPreview.preview,
    })
    const wrapper = await mountDialog()
    await chooseFile(wrapper)

    expect(document.body.querySelector('.el-dialog__title')!.textContent).toBe('Import devices')
    const errors = wrapper.find('[data-test="import-errors"]').text()
    expect(errors).toContain('Row')
    expect(errors).toContain('Asset not found or not in this site')
    expect(wrapper.find('[data-test="import-summary"]').text()).toContain('Rows: 2, valid: 1')
    expect(importButton(wrapper).text()).toBe('Import 1')
    expect(wrapper.find('[data-test="import-preview"]').text()).toContain('Default site')
    wrapper.unmount()
  })

  it('asks in English before closing after the keys have been shown', async () => {
    setLocale('en', { persist: false })
    vi.mocked(deviceImportApi.commit).mockResolvedValue({
      created: 1,
      devices: [{ deviceKey: 'k1', name: 'a', siteCode: 'default', assetCode: null, deviceSecret: 's' }],
    })
    const wrapper = await mountDialog()
    await chooseFile(wrapper)
    await importButton(wrapper).trigger('click')
    await settle()
    await wrapper.find('[data-test="import-done"]').trigger('click')
    await settle()

    expect(ElMessageBox.confirm).toHaveBeenCalledWith(
      'Secrets are shown only once and cannot be viewed after closing. Make sure you have saved the downloaded secrets file.',
      'Close import result',
      expect.objectContaining({ confirmButtonText: 'Saved, close', cancelButtonText: 'Back' }),
    )
    wrapper.unmount()
  })
})

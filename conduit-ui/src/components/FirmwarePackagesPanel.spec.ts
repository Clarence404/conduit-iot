/**
 * FirmwarePackagesPanel 组件测试（V0.4-C spec 7「固件」标签）：包列表的列（版本、文件名、大小、SHA-256 前 12 位、签名、上传人）、
 * 复制 SHA-256 全文、删除确认后调用接口并刷新、被进行中的升级占用时显示中文提示、只读身份隐藏上传与删除。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElMessageBox } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import FirmwarePackagesPanel from './FirmwarePackagesPanel.vue'
import FirmwareUploadDialog from './FirmwareUploadDialog.vue'
import { firmwareApi } from '@/api/ota'
import { copyText } from '@/utils/clipboard'
import type { FirmwarePackageView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/ota', () => ({ firmwareApi: { list: vi.fn(), upload: vi.fn(), remove: vi.fn() } }))
vi.mock('@/utils/clipboard', () => ({ copyText: vi.fn().mockResolvedValue(true) }))
vi.mock('element-plus', async (importOriginal) => {
  const actual = await importOriginal<typeof import('element-plus')>()
  return {
    ...actual,
    ElMessageBox: { ...actual.ElMessageBox, confirm: vi.fn().mockResolvedValue('confirm') },
    ElMessage: { ...actual.ElMessage, success: vi.fn(), error: vi.fn(), warning: vi.fn() },
  }
})

const SHA = '0123456789abcdef'.repeat(4)

function pkg(patch: Partial<FirmwarePackageView> = {}): FirmwarePackageView {
  return {
    id: 1,
    version: '1.1.0',
    fileName: 'meter-1.1.0.bin',
    size: 262144,
    sha256: SHA,
    sign: 'MEUCIQ',
    signAlg: 'ECDSA-SHA256',
    description: '修复计量漂移',
    createdByName: 'admin',
    createdAt: '2026-12-04T08:00:00Z',
    ...patch,
  }
}

function apiError(status: number, code: string, detail: string) {
  return new AxiosError('x', 'ERR', undefined, undefined, {
    status,
    data: { code, detail },
    statusText: '',
    headers: {},
    config: { headers: new AxiosHeaders() },
  })
}

async function mountPanel(canWrite = true) {
  const wrapper = mount(FirmwarePackagesPanel, {
    props: { productKey: 'pk1', canWrite },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return wrapper
}

function button(wrapper: ReturnType<typeof mount>, label: string) {
  return wrapper.findAll('button').find((b) => b.text() === label)
}

describe('FirmwarePackagesPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(firmwareApi.list).mockResolvedValue({
      items: [pkg(), pkg({ id: 2, version: '1.0.0', fileName: 'meter-1.0.0.bin', sign: null, signAlg: null, size: 1048576 })],
      total: 2,
      page: 1,
      size: 10,
    })
  })
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('lists packages with version, file, size, short SHA-256, signature and uploader', async () => {
    const wrapper = await mountPanel()
    expect(firmwareApi.list).toHaveBeenCalledWith('pk1', 1, 10)
    const text = wrapper.find('[data-test="package-table"]').text()
    expect(text).toContain('1.1.0')
    expect(text).toContain('meter-1.1.0.bin')
    expect(text).toContain('256.0 KiB')
    expect(text).toContain('1.0 MiB')
    expect(text).toContain('0123456789ab')
    expect(text).not.toContain(SHA)
    expect(text).toContain('有（ECDSA-SHA256）')
    expect(text).toContain('无')
    expect(text).toContain('admin')
  })

  it('copies the full SHA-256', async () => {
    const wrapper = await mountPanel()
    await wrapper.findAll('[data-test="copy-sha"]')[0]!.trigger('click')
    await settle()
    expect(copyText).toHaveBeenCalledWith(SHA)
  })

  it('pins the action column to the right so delete stays visible in a narrow window', async () => {
    const wrapper = await mountPanel()
    const btn = wrapper.findAll('[data-test="delete-package"]')[0]!
    expect(btn.element.closest('td')!.className).toContain('el-table-fixed-column--right')
  })

  it('deletes a package after confirmation and reloads', async () => {
    vi.mocked(firmwareApi.remove).mockResolvedValue(undefined)
    const wrapper = await mountPanel()
    await wrapper.findAll('[data-test="delete-package"]')[0]!.trigger('click')
    await settle()
    expect(vi.mocked(ElMessageBox.confirm).mock.calls[0]![0]).toContain('1.1.0')
    expect(firmwareApi.remove).toHaveBeenCalledWith('pk1', 1)
    expect(firmwareApi.list).toHaveBeenCalledTimes(2)
  })

  it('explains in Chinese when the package is used by an upgrade in progress', async () => {
    vi.mocked(firmwareApi.remove).mockRejectedValue(apiError(409, 'PACKAGE_IN_USE', 'in use'))
    const wrapper = await mountPanel()
    await wrapper.findAll('[data-test="delete-package"]')[0]!.trigger('click')
    await settle()
    expect(ElMessage.error).toHaveBeenCalledWith(expect.stringContaining('进行中的升级'))
  })

  it('opens the upload dialog and reloads after an upload', async () => {
    const wrapper = await mountPanel()
    await button(wrapper, '上传固件')!.trigger('click')
    await settle()
    const dialog = wrapper.findComponent(FirmwareUploadDialog)
    expect(dialog.props('modelValue')).toBe(true)
    expect(dialog.props('productKey')).toBe('pk1')
    dialog.vm.$emit('uploaded', pkg({ id: 9 }))
    await settle()
    expect(firmwareApi.list).toHaveBeenCalledTimes(2)
  })

  it('hides upload and delete from a read-only identity', async () => {
    const wrapper = await mountPanel(false)
    expect(button(wrapper, '上传固件')).toBeUndefined()
    expect(wrapper.find('[data-test="delete-package"]').exists()).toBe(false)
    // 仍可查看与复制
    expect(wrapper.find('[data-test="copy-sha"]').exists()).toBe(true)
  })
})

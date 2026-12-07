/**
 * FirmwareUploadDialog 组件测试（V0.4-C spec 7）：版本号前端校验、签名与算法成对、选择文件后上传并显示进度条、
 * 上传成功发出 uploaded 并关闭、CHECKSUM_MISMATCH / PACKAGE_VERSION_EXISTS 显示中文提示且保留对话框。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import FirmwareUploadDialog from './FirmwareUploadDialog.vue'
import { firmwareApi } from '@/api/ota'
import type { FirmwarePackageView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/ota', () => ({ firmwareApi: { list: vi.fn(), upload: vi.fn(), remove: vi.fn() } }))

const pkg: FirmwarePackageView = {
  id: 3,
  version: '1.1.0',
  fileName: 'meter-1.1.0.bin',
  size: 262144,
  sha256: 'a'.repeat(64),
  sign: null,
  signAlg: null,
  description: null,
  createdByName: 'admin',
  createdAt: '2026-12-04T08:00:00Z',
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

interface Vm {
  form: { version: string; sha256: string; sign: string; signAlg: string; description: string }
}

async function mountDialog() {
  const wrapper = mount(FirmwareUploadDialog, {
    props: { modelValue: true, productKey: 'pk1' },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  await settle()
  return { wrapper, vm: wrapper.vm as unknown as Vm }
}

async function chooseFile(wrapper: VueWrapper, size = 16) {
  const input = wrapper.find('input[type="file"]')
  const file = new File([new Uint8Array(size)], 'meter-1.1.0.bin', { type: 'application/octet-stream' })
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
  await settle()
  return file
}

function submit(wrapper: VueWrapper) {
  return wrapper.find('[data-test="upload-submit"]')
}

describe('FirmwareUploadDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
  })
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('validates the version format before uploading', async () => {
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '.bad version'
    await settle()
    expect(wrapper.find('[data-test="version-error"]').text()).toContain('字母或数字开头')
    expect(submit(wrapper).attributes('disabled')).toBeDefined()

    vm.form.version = '1.1.0'
    await settle()
    expect(wrapper.find('[data-test="version-error"]').exists()).toBe(false)
    expect(submit(wrapper).attributes('disabled')).toBeUndefined()
  })

  it('requires the algorithm when a signature is given and checks the SHA-256 format', async () => {
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    vm.form.sign = 'MEUCIQ'
    await settle()
    expect(wrapper.find('[data-test="sign-alg-error"]').exists()).toBe(true)
    expect(submit(wrapper).attributes('disabled')).toBeDefined()
    vm.form.signAlg = 'ECDSA-SHA256'
    vm.form.sha256 = 'xyz'
    await settle()
    expect(wrapper.find('[data-test="sha-error"]').exists()).toBe(true)
    expect(submit(wrapper).attributes('disabled')).toBeDefined()
  })

  it('rejects a file over 64 MiB without uploading', async () => {
    const { wrapper, vm } = await mountDialog()
    const input = wrapper.find('input[type="file"]')
    const big = new File(['x'], 'big.bin')
    Object.defineProperty(big, 'size', { value: 64 * 1024 * 1024 + 1 })
    Object.defineProperty(input.element, 'files', { value: [big], configurable: true })
    await input.trigger('change')
    vm.form.version = '1.1.0'
    await settle()
    expect(wrapper.find('[data-test="file-error"]').text()).toContain('64 MiB')
    expect(submit(wrapper).attributes('disabled')).toBeDefined()
  })

  it('uploads with a progress bar, emits uploaded and closes', async () => {
    let finish: (v: FirmwarePackageView) => void = () => {}
    vi.mocked(firmwareApi.upload).mockImplementation((_pk, _fields, _file, onProgress) => {
      onProgress?.(42)
      return new Promise((resolve) => (finish = resolve))
    })
    const { wrapper, vm } = await mountDialog()
    const file = await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    vm.form.description = '修复计量漂移'
    await settle()
    await submit(wrapper).trigger('click')
    await settle()

    expect(firmwareApi.upload).toHaveBeenCalledWith(
      'pk1',
      { version: '1.1.0', sha256: '', sign: '', signAlg: '', description: '修复计量漂移' },
      file,
      expect.any(Function),
    )
    expect(wrapper.find('[data-test="upload-progress"]').text()).toContain('42%')

    finish(pkg)
    await settle()
    expect(wrapper.emitted('uploaded')![0]).toEqual([pkg])
    expect(wrapper.emitted('update:modelValue')![0]).toEqual([false])
  })

  it('shows the uploaded bytes while sending and a saving hint once the file is fully sent', async () => {
    let report: (p: number) => void = () => {}
    vi.mocked(firmwareApi.upload).mockImplementation((_pk, _fields, _file, onProgress) => {
      report = (p) => onProgress?.(p)
      return new Promise(() => {})
    })
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper, 2 * 1024 * 1024)
    vm.form.version = '1.1.0'
    await settle()
    await submit(wrapper).trigger('click')
    await settle()
    // 刚点上传、还没有进度事件：立刻出现状态，而不是什么都不显示
    expect(wrapper.find('[data-test="upload-status"]').text()).toContain('正在上传')

    report(50)
    await settle()
    expect(wrapper.find('[data-test="upload-status"]').text()).toContain('1.0 MiB / 2.0 MiB')

    report(100)
    await settle()
    expect(wrapper.find('[data-test="upload-status"]').text()).toContain('服务器正在保存')
    expect(submit(wrapper).text()).toContain('保存中')
  })

  it('explains why upload is disabled when a file is chosen but the version is empty', async () => {
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    await settle()
    expect(wrapper.find('[data-test="submit-hint"]').text()).toContain('请先填写版本号')
    vm.form.version = '1.1.0'
    await settle()
    expect(wrapper.find('[data-test="submit-hint"]').exists()).toBe(false)
  })

  it('shows CHECKSUM_MISMATCH in Chinese and keeps the dialog open', async () => {
    vi.mocked(firmwareApi.upload).mockRejectedValue(apiError(400, 'CHECKSUM_MISMATCH', 'checksum mismatch'))
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    vm.form.sha256 = 'b'.repeat(64)
    await settle()
    await submit(wrapper).trigger('click')
    await settle()
    expect(wrapper.find('[data-test="upload-error"]').text()).toContain('SHA-256 与填写的校验值不一致')
    expect(wrapper.emitted('uploaded')).toBeUndefined()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('shows PACKAGE_VERSION_EXISTS in Chinese', async () => {
    vi.mocked(firmwareApi.upload).mockRejectedValue(apiError(409, 'PACKAGE_VERSION_EXISTS', 'exists'))
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    await settle()
    await submit(wrapper).trigger('click')
    await settle()
    expect(wrapper.find('[data-test="upload-error"]').text()).toContain('已有同版本的固件包')
  })
})

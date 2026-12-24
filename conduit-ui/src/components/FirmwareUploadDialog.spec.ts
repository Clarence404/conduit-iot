/**
 * FirmwareUploadDialog 组件测试（V0.4-C spec 7；2026-12-07 选中即上传）：选中文件即上传并在文件行显示进度（首个进度前为「正在准备上传」）、
 * 移除已上传的文件 / 取消上传、
 * 服务器校验中与完成后的大小 / SHA-256、上传失败重试、换文件中止并删除旧暂存、文件未传完时「保存」置灰并说明原因、
 * 保存只提交元数据、填写的 SHA-256 与上传结果不一致就地提示、关闭对话框删除暂存、版本号与签名前端校验、
 * PACKAGE_VERSION_EXISTS / STAGING_NOT_FOUND 显示中文。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import FirmwareUploadDialog from './FirmwareUploadDialog.vue'
import { firmwareApi } from '@/api/ota'
import { setLocale } from '@/i18n'
import type { FirmwarePackageView, FirmwareStagingView } from '@/api/types'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/ota', () => ({
  firmwareApi: { list: vi.fn(), stage: vi.fn(), discardStaging: vi.fn(), create: vi.fn(), remove: vi.fn() },
}))

const SHA = 'ab12cd34ef56'.padEnd(64, '0')

const pkg: FirmwarePackageView = {
  id: 3,
  version: '1.1.0',
  fileName: 'meter-1.1.0.bin',
  size: 2 * 1024 * 1024,
  sha256: SHA,
  sign: null,
  signAlg: null,
  description: null,
  createdByName: 'admin',
  createdAt: '2026-12-04T08:00:00Z',
}

function staged(id = 3, size = 2 * 1024 * 1024): FirmwareStagingView {
  return { id, fileName: 'meter-1.1.0.bin', size, sha256: SHA }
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

/** 手动控制的上传：report 报进度，finish / fail 结束 */
function controlledStage() {
  const calls: { report: (p: number) => void; finish: (v: FirmwareStagingView) => void; fail: (e: unknown) => void; signal?: AbortSignal }[] = []
  vi.mocked(firmwareApi.stage).mockImplementation((_pk, _file, onProgress, signal) => {
    return new Promise((resolve, reject) => {
      calls.push({ report: (p) => onProgress?.(p), finish: resolve, fail: reject, signal })
    })
  })
  return calls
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

async function chooseFile(wrapper: VueWrapper, size = 2 * 1024 * 1024, name = 'meter-1.1.0.bin') {
  const input = wrapper.find('input[type="file"]')
  const file = new File([new Uint8Array(Math.min(size, 16))], name, { type: 'application/octet-stream' })
  Object.defineProperty(file, 'size', { value: size })
  Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
  await input.trigger('change')
  await settle()
  return file
}

const saveBtn = (w: VueWrapper) => w.find('[data-test="upload-submit"]')
const status = (w: VueWrapper) => w.find('[data-test="upload-status"]')
const hint = (w: VueWrapper) => w.find('[data-test="submit-hint"]')

describe('FirmwareUploadDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(firmwareApi.discardStaging).mockResolvedValue(undefined)
  })
  afterEach(() => {
    document.body.innerHTML = ''
  })

  it('starts uploading as soon as a file is chosen and shows progress next to the file', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    const file = await chooseFile(wrapper)

    expect(firmwareApi.stage).toHaveBeenCalledWith('pk1', file, expect.any(Function), expect.any(AbortSignal))
    // 浏览器报出第一个进度之前：立刻显示滚动的进度条与「正在准备上传」，不让界面看起来没反应
    expect(status(wrapper).text()).toContain('正在准备上传（2.0 MiB）')
    expect(wrapper.find('[data-test="upload-progress"] .el-progress-bar__inner').classes()).toContain('el-progress-bar__inner--indeterminate')

    calls[0]!.report(50)
    await settle()
    expect(status(wrapper).text()).toContain('已传 1.0 MiB / 2.0 MiB')
    expect(wrapper.find('[data-test="upload-progress"]').text()).toContain('50%')

    calls[0]!.report(100)
    await settle()
    expect(status(wrapper).text()).toContain('服务器校验中')

    calls[0]!.finish(staged())
    await settle()
    expect(status(wrapper).text()).toContain('已上传 · 2.0 MiB · SHA-256 ab12cd34ef56')
    expect(wrapper.find('[data-test="upload-progress"]').exists()).toBe(false)
  })

  it('keeps save disabled with a reason until the file is uploaded and the version is filled', async () => {
    const calls = controlledStage()
    const { wrapper, vm } = await mountDialog()
    expect(hint(wrapper).text()).toContain('请先选择固件文件')

    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    await settle()
    expect(saveBtn(wrapper).attributes('disabled')).toBeDefined()
    expect(hint(wrapper).text()).toContain('文件上传完成后才能保存')

    calls[0]!.finish(staged())
    vm.form.version = ''
    await settle()
    expect(hint(wrapper).text()).toContain('请先填写版本号')

    vm.form.version = '1.1.0'
    await settle()
    expect(hint(wrapper).exists()).toBe(false)
    expect(saveBtn(wrapper).attributes('disabled')).toBeUndefined()
  })

  it('saves only the metadata with the staging id, emits uploaded and closes', async () => {
    vi.mocked(firmwareApi.stage).mockResolvedValue(staged(7))
    vi.mocked(firmwareApi.create).mockResolvedValue(pkg)
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    vm.form.description = '修复计量漂移'
    await settle()

    await saveBtn(wrapper).trigger('click')
    await settle()

    expect(firmwareApi.create).toHaveBeenCalledWith('pk1', 7, {
      version: '1.1.0',
      sha256: '',
      sign: '',
      signAlg: '',
      description: '修复计量漂移',
    })
    expect(wrapper.emitted('uploaded')![0]).toEqual([pkg])
    expect(wrapper.emitted('update:modelValue')![0]).toEqual([false])
    // 已保存的暂存不能被删除
    await wrapper.setProps({ modelValue: false })
    await settle()
    expect(firmwareApi.discardStaging).not.toHaveBeenCalled()
  })

  it('aborts the running upload and discards the previous staging when the file is changed', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    await chooseFile(wrapper, 1024, 'a.bin')
    calls[0]!.finish(staged(11, 1024))
    await settle()

    await chooseFile(wrapper, 2048, 'b.bin')
    expect(firmwareApi.discardStaging).toHaveBeenCalledWith('pk1', 11)
    await chooseFile(wrapper, 4096, 'c.bin')
    expect(calls[1]!.signal!.aborted).toBe(true)
    expect(firmwareApi.stage).toHaveBeenCalledTimes(3)

    // 被换掉的上传如果仍然完成了，结果到达后立即删除，不影响当前文件
    calls[1]!.finish(staged(12, 2048))
    await settle()
    expect(firmwareApi.discardStaging).toHaveBeenCalledWith('pk1', 12)
    expect(status(wrapper).text()).toContain('正在准备上传（4.0 KiB）')
  })

  it('shows the failure with a retry button and uploads the same file again', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    const file = await chooseFile(wrapper)
    calls[0]!.fail(apiError(400, 'FILE_TOO_LARGE', '固件文件不能超过 64 MiB'))
    await settle()
    expect(status(wrapper).text()).toContain('上传失败：固件文件不能超过 64 MiB')
    expect(hint(wrapper).text()).toContain('文件上传失败')

    await wrapper.find('[data-test="upload-retry"]').trigger('click')
    await settle()
    expect(firmwareApi.stage).toHaveBeenCalledTimes(2)
    expect(vi.mocked(firmwareApi.stage).mock.calls[1]![1]).toBe(file)
  })

  it('discards the staging when the dialog is closed, including a running upload', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    await chooseFile(wrapper)
    calls[0]!.finish(staged(21))
    await settle()

    await wrapper.findAll('button').find((b) => b.text() === '取消')!.trigger('click')
    await settle()
    expect(firmwareApi.discardStaging).toHaveBeenCalledWith('pk1', 21)

    // 上传中关闭：中止请求
    const second = await mountDialog()
    await chooseFile(second.wrapper)
    await second.wrapper.setProps({ modelValue: false })
    await settle()
    expect(calls[1]!.signal!.aborted).toBe(true)
  })

  it('removes an uploaded file: discards the staging and lets the user choose again', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    await chooseFile(wrapper)
    expect(wrapper.find('[data-test="upload-remove"]').text()).toBe('取消上传')
    calls[0]!.finish(staged(31))
    await settle()
    expect(wrapper.find('[data-test="upload-remove"]').text()).toBe('移除')

    await wrapper.find('[data-test="upload-remove"]').trigger('click')
    await settle()
    expect(firmwareApi.discardStaging).toHaveBeenCalledWith('pk1', 31)
    expect(status(wrapper).exists()).toBe(false)
    expect((wrapper.find('input[type="file"]').element as HTMLInputElement).value).toBe('')
    expect(hint(wrapper).text()).toContain('请先选择固件文件')
  })

  it('cancels a running upload from the file row', async () => {
    const calls = controlledStage()
    const { wrapper } = await mountDialog()
    await chooseFile(wrapper)
    await wrapper.find('[data-test="upload-remove"]').trigger('click')
    await settle()
    expect(calls[0]!.signal!.aborted).toBe(true)
    expect(status(wrapper).exists()).toBe(false)
  })

  it('rejects a file over 64 MiB without uploading', async () => {
    const { wrapper } = await mountDialog()
    await chooseFile(wrapper, 64 * 1024 * 1024 + 1)
    expect(wrapper.find('[data-test="file-error"]').text()).toContain('64 MiB')
    expect(firmwareApi.stage).not.toHaveBeenCalled()
    expect(saveBtn(wrapper).attributes('disabled')).toBeDefined()
  })

  it('validates the version format and the signature algorithm', async () => {
    vi.mocked(firmwareApi.stage).mockResolvedValue(staged())
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '.bad version'
    await settle()
    expect(wrapper.find('[data-test="version-error"]').text()).toContain('字母或数字开头')
    expect(saveBtn(wrapper).attributes('disabled')).toBeDefined()

    vm.form.version = '1.1.0'
    vm.form.sign = 'MEUCIQ'
    await settle()
    expect(wrapper.find('[data-test="sign-alg-error"]').exists()).toBe(true)
    expect(saveBtn(wrapper).attributes('disabled')).toBeDefined()
  })

  it('flags a SHA-256 that does not match the uploaded file', async () => {
    vi.mocked(firmwareApi.stage).mockResolvedValue(staged())
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    vm.form.sha256 = 'f'.repeat(64)
    await settle()
    expect(wrapper.find('[data-test="sha-error"]').text()).toContain('不一致')
    expect(saveBtn(wrapper).attributes('disabled')).toBeDefined()

    vm.form.sha256 = SHA.toUpperCase()
    await settle()
    expect(wrapper.find('[data-test="sha-error"]').exists()).toBe(false)
    expect(saveBtn(wrapper).attributes('disabled')).toBeUndefined()
  })

  it('shows PACKAGE_VERSION_EXISTS in Chinese and keeps the dialog open', async () => {
    vi.mocked(firmwareApi.stage).mockResolvedValue(staged())
    vi.mocked(firmwareApi.create).mockRejectedValue(apiError(409, 'PACKAGE_VERSION_EXISTS', 'exists'))
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    await settle()
    await saveBtn(wrapper).trigger('click')
    await settle()
    expect(wrapper.find('[data-test="upload-error"]').text()).toContain('已有同版本的固件包')
    expect(wrapper.emitted('uploaded')).toBeUndefined()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
    // 换个版本号即可再次保存，不用重新上传
    expect(status(wrapper).text()).toContain('已上传')
  })

  it('asks to choose the file again when the staging has expired', async () => {
    vi.mocked(firmwareApi.stage).mockResolvedValue(staged())
    vi.mocked(firmwareApi.create).mockRejectedValue(apiError(404, 'STAGING_NOT_FOUND', '上传的文件已过期或不存在，请重新选择文件'))
    const { wrapper, vm } = await mountDialog()
    await chooseFile(wrapper)
    vm.form.version = '1.1.0'
    await settle()
    await saveBtn(wrapper).trigger('click')
    await settle()
    expect(wrapper.find('[data-test="upload-error"]').text()).toContain('请重新选择文件')
    expect(status(wrapper).exists()).toBe(false)
    expect(hint(wrapper).text()).toContain('请先选择固件文件')
  })

  it('shows the front-end validation messages without Chinese in English', async () => {
    setLocale('en', { persist: false })
    const { wrapper, vm } = await mountDialog()
    const ascii = /^[\x00-\x7F…·]+$/
    expect(hint(wrapper).text()).toMatch(ascii)

    await chooseFile(wrapper, 0)
    expect(wrapper.find('[data-test="file-error"]').text()).toMatch(ascii)

    vi.mocked(firmwareApi.stage).mockResolvedValue(staged())
    await chooseFile(wrapper)
    vm.form.version = '.bad version'
    vm.form.sha256 = 'xyz'
    vm.form.sign = 'MEUCIQ'
    await settle()
    for (const id of ['version-error', 'sha-error', 'sign-alg-error']) {
      expect(wrapper.find(`[data-test="${id}"]`).text()).toMatch(ascii)
    }
    expect(status(wrapper).text()).toMatch(ascii)
    expect(hint(wrapper).text()).toMatch(ascii)
  })
})

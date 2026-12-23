/**
 * HistoryExportDialog 组件测试（V0.6-B spec 4.4、4.5）：打开时带入当前曲线的测点与时间范围；原始粒度不预估行数；
 * 聚合粒度按与服务端同一公式预估行数；选 1 天时注明按 UTC 日对齐；没有测点时禁用；确定后以 Blob 保存并关闭；
 * 导出中按钮「导出中…」；服务端 EXPORT_TOO_LARGE 提示行数与上限。
 */
import { setLocale } from '@/i18n'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElMessage, ElRadioGroup, ElSelect } from 'element-plus'
import { AxiosError, AxiosHeaders } from 'axios'
import HistoryExportDialog from './HistoryExportDialog.vue'
import { exportHistory } from '@/api/exports'
import { downloadBlob } from '@/utils/download'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/exports', async (importOriginal) => ({
  ...(await importOriginal<typeof import('@/api/exports')>()),
  exportHistory: vi.fn(),
}))
vi.mock('@/utils/download', () => ({ downloadBlob: vi.fn() }))

const HOUR = 3_600_000
const FROM = Date.UTC(2026, 11, 16, 0, 0, 30)
const TO = FROM + HOUR
const CANDIDATES = [
  { identifier: 'pac', label: '交流功率（pac）', numeric: true },
  { identifier: 'eday', label: '日发电量（eday）', numeric: true },
]
const file = { blob: new Blob(['a']), filename: '历史-dk1-20261216093000.csv', partial: false }

function mountDialog(props: Partial<{ initialProperties: string[]; initialRange: { from: number; to: number } }> = {}) {
  return mount(HistoryExportDialog, {
    props: {
      modelValue: true,
      deviceKey: 'dk1',
      candidates: CANDIDATES,
      initialProperties: ['pac'],
      initialRange: { from: FROM, to: TO },
      ...props,
    },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
}

function q(selector: string) {
  return document.body.querySelector(selector) as HTMLElement
}

describe('HistoryExportDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(exportHistory).mockResolvedValue(file)
  })
  afterEach(() => {
    vi.restoreAllMocks()
    document.body.innerHTML = ''
  })

  it('does not estimate rows for raw data', async () => {
    mountDialog()
    await settle()
    expect(q('[data-test="estimate"]').textContent).toContain('原始粒度无法预估行数')
    expect((q('[data-test="history-export-submit"]') as HTMLButtonElement).disabled).toBe(false)
  })

  it('estimates aggregated rows with the server formula', async () => {
    const w = mountDialog()
    await settle()
    w.findComponent(ElRadioGroup).vm.$emit('update:modelValue', '1m')
    await settle()
    // from 不在分钟边界：⌈(to − floor(from)) ÷ 1 分钟⌉ = 61
    expect(q('[data-test="estimate"]').textContent).toContain('预计 61 行')
    expect(q('[data-test="utc-note"]')).toBeNull()
  })

  it('notes UTC day alignment for 1d', async () => {
    const w = mountDialog()
    await settle()
    w.findComponent(ElRadioGroup).vm.$emit('update:modelValue', '1d')
    await settle()
    expect(q('[data-test="utc-note"]').textContent).toContain('按 UTC 日对齐')
    expect(q('[data-test="estimate"]').textContent).toContain('预计 1 行')
  })

  it('disables confirm without properties', async () => {
    const w = mountDialog({ initialProperties: [] })
    await settle()
    expect((q('[data-test="history-export-submit"]') as HTMLButtonElement).disabled).toBe(true)
    w.findComponent(ElSelect).vm.$emit('update:modelValue', ['eday'])
    await settle()
    expect((q('[data-test="history-export-submit"]') as HTMLButtonElement).disabled).toBe(false)
  })

  it('exports the chosen bucket and closes', async () => {
    const w = mountDialog()
    await settle()
    w.findComponent(ElRadioGroup).vm.$emit('update:modelValue', '15m')
    await settle()
    q('[data-test="history-export-submit"]').click()
    await settle()
    expect(exportHistory).toHaveBeenCalledWith({ deviceKey: 'dk1', properties: ['pac'], from: FROM, to: TO, bucket: '15m' })
    expect(downloadBlob).toHaveBeenCalledWith(file.blob, '历史-dk1-20261216093000.csv')
    expect(w.emitted('update:modelValue')?.at(-1)).toEqual([false])
  })

  it('shows the busy label while exporting and keeps the dialog on errors', async () => {
    let reject: (e: unknown) => void = () => {}
    vi.mocked(exportHistory).mockImplementation(() => new Promise((_, r) => (reject = r)))
    const error = vi.spyOn(ElMessage, 'error')
    const w = mountDialog()
    await settle()
    q('[data-test="history-export-submit"]').click()
    await settle()
    expect(q('[data-test="history-export-submit"]').textContent).toContain('导出中…')
    const config = { headers: new AxiosHeaders() }
    reject(new AxiosError('x', 'ERR', config, null, {
      status: 400, statusText: '', headers: {}, config,
      data: { code: 'EXPORT_TOO_LARGE', detail: 'd', total: 250_000, limit: 200_000 },
    }))
    await settle()
    expect(error).toHaveBeenCalledWith('超过导出上限（共 250,000 行，上限 200,000 行），请缩小范围')
    expect(w.emitted('update:modelValue')).toBeUndefined()
    expect(q('[data-test="history-export-submit"]').textContent).toContain('确定')
  })

  it('renders in English', async () => {
    setLocale('en', { persist: false })
    const w = mountDialog()
    await settle()
    for (const s of ['Export history data', 'Granularity', 'Raw', '1 minute', '1 day', 'Properties', 'Time range', 'Row count cannot be estimated', 'Cancel', 'OK']) {
      expect(document.body.textContent).toContain(s)
    }
    w.findComponent(ElRadioGroup).vm.$emit('update:modelValue', '1d')
    await settle()
    expect(q('[data-test="estimate"]').textContent).toContain('Estimated rows: 1')
    expect(q('[data-test="utc-note"]').textContent).toContain('UTC')
    expect(document.body.textContent).not.toMatch(/粒度|原始|预计/)
  })
})

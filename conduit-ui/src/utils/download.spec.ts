/** utils/download 测试：downloadBlob 以对象 URL 与 a[download] 保存服务端返回的 Blob（V0.6-B 导出），随后释放 URL。 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { downloadBlob } from './download'

describe('downloadBlob', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    vi.useRealTimers()
  })

  it('saves the blob under the given filename and revokes the URL', () => {
    vi.useFakeTimers()
    const create = vi.fn(() => 'blob:x')
    const revoke = vi.fn()
    Object.assign(URL, { createObjectURL: create, revokeObjectURL: revoke })
    const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      expect(this.download).toBe('设备-20261216093000.csv')
      expect(this.getAttribute('href')).toBe('blob:x')
    })
    const blob = new Blob(['a'])
    downloadBlob(blob, '设备-20261216093000.csv')
    expect(create).toHaveBeenCalledWith(blob)
    expect(click).toHaveBeenCalledTimes(1)
    vi.runAllTimers()
    expect(revoke).toHaveBeenCalledWith('blob:x')
  })
})

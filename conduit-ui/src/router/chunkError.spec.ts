/** chunk 加载失败兜底测试：识别各浏览器的动态导入错误并按当前语言提示；其他错误不提示；真实 router 已注册该处理函数 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { ElMessage } from 'element-plus'
import { handleRouterError, isChunkLoadError } from './chunkError'
import { setLocale } from '@/i18n'

describe('chunkError', () => {
  afterEach(() => {
    vi.restoreAllMocks()
    setLocale('zh-CN', { persist: false })
  })

  it('recognizes dynamic import failures', () => {
    expect(isChunkLoadError(new TypeError('Failed to fetch dynamically imported module: /assets/AlarmListView-x.js'))).toBe(true)
    expect(isChunkLoadError(new TypeError('error loading dynamically imported module'))).toBe(true)
    expect(isChunkLoadError(new TypeError('Importing a module script failed.'))).toBe(true)
    expect(isChunkLoadError(new Error('Unable to preload CSS for /assets/a.css'))).toBe(true)
    expect(isChunkLoadError(Object.assign(new Error('x'), { name: 'ChunkLoadError' }))).toBe(true)
    expect(isChunkLoadError(new Error('boom'))).toBe(false)
    expect(isChunkLoadError('Failed to fetch dynamically imported module')).toBe(false)
  })

  it('showsChunkLoadMessageInCurrentLanguage', () => {
    const toast = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    expect(handleRouterError(new TypeError('Failed to fetch dynamically imported module: /a.js'))).toBe(true)
    expect(toast).toHaveBeenLastCalledWith('页面资源加载失败，请刷新页面重试')
    setLocale('en', { persist: false })
    handleRouterError(new TypeError('Failed to fetch dynamically imported module: /a.js'))
    expect(toast).toHaveBeenLastCalledWith('Failed to load page resources; refresh the page and try again')
  })

  it('ignoresOtherErrors', () => {
    const toast = vi.spyOn(ElMessage, 'error').mockImplementation(() => ({ close: () => {} }) as never)
    expect(handleRouterError(new Error('boom'))).toBe(false)
    expect(toast).not.toHaveBeenCalled()
  })
})

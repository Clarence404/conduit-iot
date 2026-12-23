/**
 * LanguageMenu 组件测试：已登录时切换即生效并经 PUT /api/v1/me 保存账号语言；保存失败提示且保持已切换的语言；未登录只切本机不发请求。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import { createPinia, setActivePinia } from 'pinia'
import LanguageMenu from './LanguageMenu.vue'
import { http } from '@/api/client'
import { currentLocale } from '@/i18n'
import { createTestPinia, settle } from '@/test/viewTestUtils'

vi.mock('@/api/client', () => ({ http: { put: vi.fn(), get: vi.fn(), post: vi.fn(), delete: vi.fn() } }))

/** 挂载语言菜单并点「English」 */
async function chooseEnglish(pinia: ReturnType<typeof createPinia>) {
  const wrapper = mount(LanguageMenu, { global: { plugins: [pinia, ElementPlus] }, attachTo: document.body })
  await wrapper.find('[data-test="language-trigger"]').trigger('click')
  await settle()
  const item = [...document.body.querySelectorAll<HTMLElement>('[data-test="language-option"]')].find((el) => el.textContent?.includes('English'))
  expect(item).toBeTruthy()
  item!.click()
  await settle()
  return wrapper
}

describe('LanguageMenu', () => {
  beforeEach(() => {
    localStorage.clear()
    vi.clearAllMocks()
    document.body.innerHTML = ''
  })

  it('switchesAndSaves', async () => {
    vi.mocked(http.put).mockResolvedValue({ data: { username: 'admin', locale: 'en' } })
    const wrapper = await chooseEnglish(createTestPinia())

    expect(currentLocale()).toBe('en')
    expect(http.put).toHaveBeenCalledWith('/api/v1/me', { locale: 'en' })
    expect(JSON.stringify(vi.mocked(http.put).mock.calls[0][1])).toBe('{"locale":"en"}')
    wrapper.unmount()
  })

  it('saveFailureKeepsLocale', async () => {
    vi.mocked(http.put).mockRejectedValue(Object.assign(new Error('500'), { response: { status: 500 } }))
    const wrapper = await chooseEnglish(createTestPinia())

    expect(document.body.textContent).toContain('Failed to save language preference')
    expect(currentLocale()).toBe('en')
    wrapper.unmount()
  })

  it('anonymousNoSave', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const wrapper = await chooseEnglish(pinia)

    expect(currentLocale()).toBe('en')
    expect(http.put).not.toHaveBeenCalled()
    wrapper.unmount()
  })
})

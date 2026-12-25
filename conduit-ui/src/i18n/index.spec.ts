/** i18n 入口的单元测试：setLocale 的全部副作用、启动时按本机偏好初始化、非组件模块在调用时取文字（不被导入时冻结）。 */
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { currentLocale, elementLocale, i18n, initLocale, intlLocale, setLocale, t, useLocaleRef } from './index'
import { createHttp } from '@/api/http'
import { UI_STORAGE_KEY, useUiStore } from '@/stores/ui'

/** 模拟一个非组件模块：导入时不求值，调用时经 t 取标签 */
function statusLabel(): string {
  return t('errors.network')
}

function storedPrefs(): Record<string, unknown> | null {
  const raw = localStorage.getItem(UI_STORAGE_KEY)
  return raw ? (JSON.parse(raw) as Record<string, unknown>) : null
}

describe('setLocale', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
  })

  afterEach(() => {
    setLocale('zh-CN', { persist: false })
    localStorage.clear()
  })

  it('setLocaleSideEffects: switches vue-i18n, <html lang>, Element Plus, axios header and saves the preference', () => {
    const http = createHttp({ getToken: () => null, setToken: () => {}, onAuthFailed: () => {} })

    setLocale('en')

    expect(i18n.global.locale.value).toBe('en')
    expect(currentLocale()).toBe('en')
    expect(useLocaleRef().value).toBe('en')
    expect(intlLocale()).toBe('en')
    expect(document.documentElement.lang).toBe('en')
    expect(elementLocale.value.name).toBe('en')
    expect(http.defaults.headers.common['Accept-Language']).toBe('en')
    expect(createHttp({ getToken: () => null, setToken: () => {}, onAuthFailed: () => {} }).defaults.headers.common['Accept-Language']).toBe('en')
    expect(storedPrefs()?.locale).toBe('en')
    expect(useUiStore().locale).toBe('en')

    setLocale('zh-CN')

    expect(document.documentElement.lang).toBe('zh-CN')
    expect(elementLocale.value.name).toBe('zh-cn')
    expect(http.defaults.headers.common['Accept-Language']).toBe('zh-CN')
    expect(storedPrefs()?.locale).toBe('zh-CN')
  })

  it('setLocaleSideEffects: persist false does not write the preference', () => {
    setLocale('en', { persist: false })

    expect(currentLocale()).toBe('en')
    expect(storedPrefs()).toBeNull()
  })

  it('persist false still syncs the ui store, so a later preference save keeps the current language', () => {
    const ui = useUiStore()

    setLocale('en', { persist: false })

    expect(ui.locale).toBe('en')
    expect(storedPrefs()).toBeNull()
    ui.setTheme('dark')
    expect(storedPrefs()?.locale).toBe('en')
  })

  it('keeps the other preferences when saving the language', () => {
    localStorage.setItem(UI_STORAGE_KEY, JSON.stringify({ theme: 'dark', sidebarStyle: 'light', sidebarCollapsed: true, latestView: 'table' }))

    setLocale('en')

    expect(storedPrefs()).toEqual({ theme: 'dark', sidebarStyle: 'light', sidebarCollapsed: true, foldedGroups: [], latestView: 'table', locale: 'en' })
  })
})

describe('initLocale', () => {
  afterEach(() => {
    setLocale('zh-CN', { persist: false })
    localStorage.clear()
  })

  it('initFromPrefs: starts in English when the saved preference is en, without writing back', () => {
    localStorage.setItem(UI_STORAGE_KEY, JSON.stringify({ locale: 'en' }))

    initLocale()

    expect(currentLocale()).toBe('en')
    expect(document.documentElement.lang).toBe('en')
    expect(localStorage.getItem(UI_STORAGE_KEY)).toBe(JSON.stringify({ locale: 'en' }))
  })

  it('initFromPrefs: an invalid saved value falls back to zh-CN', () => {
    setLocale('en', { persist: false })
    localStorage.setItem(UI_STORAGE_KEY, JSON.stringify({ locale: 'fr' }))

    initLocale()

    expect(currentLocale()).toBe('zh-CN')
  })
})

describe('module-level labels', () => {
  afterEach(() => {
    setLocale('zh-CN', { persist: false })
  })

  it('labelsFollowLocaleAfterImport: a helper imported earlier returns English after switching', () => {
    expect(statusLabel()).toBe('无法连接服务器')

    setLocale('en', { persist: false })

    expect(statusLabel()).toBe('Unable to reach the server')
  })
})

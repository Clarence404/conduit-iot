/**
 * 界面国际化入口（国际化 A spec 第 5 节）：vue-i18n 实例（Composition 模式）与语言切换。
 * 语言只有 zh-CN（缺省）与 en。setLocale 一次完成全部副作用：vue-i18n 当前语言、<html lang>、Element Plus 语言包、
 * 全部 Axios 实例的 Accept-Language 默认头（服务端据此本地化错误 detail）、本机偏好 conduit.ui 的 locale 字段。
 * ECharts 的语言由各图表组件创建实例时经 utils/echarts 的 chartLocale() 取得，语言变化时与主题变化一样重建。
 *
 * 非组件模块（工具函数、组合式函数里的常量）必须在调用时经 t 取文字，不得在模块顶层求值后缓存：
 * 导入时求值的常量会冻结在当时的语言，切换后仍是旧语言。
 */
import { computed, ref, type ComputedRef } from 'vue'
import { createI18n } from 'vue-i18n'
import { getActivePinia } from 'pinia'
import type { Language } from 'element-plus/es/locale'
import elZhCn from 'element-plus/es/locale/lang/zh-cn'
import elEn from 'element-plus/es/locale/lang/en'
import zhCN, { type MessageSchema } from '@/locales/zh-CN'
import en from '@/locales/en'
import { setAcceptLanguage } from '@/api/http'
import { loadPrefs, savePrefs, useUiStore } from '@/stores/ui'

/** 界面语言 */
export type AppLocale = 'zh-CN' | 'en'

const LOCALES: readonly AppLocale[] = ['zh-CN', 'en']

/** vue-i18n 实例：Composition 模式，缺省与回退语言均为中文 */
export const i18n = createI18n<[MessageSchema], AppLocale, false>({
  legacy: false,
  locale: 'zh-CN',
  fallbackLocale: 'zh-CN',
  messages: { 'zh-CN': zhCN, en },
})

/** 全局翻译函数，供非组件模块在调用时取文字（组件内可用 useI18n().t 或模板里的 $t） */
export const t = i18n.global.t

const elementLanguage = ref<Language>(elZhCn)

/** 当前语言对应的 Element Plus 语言包：交给 App.vue 的 el-config-provider，并由 install.ts 在应用级提供（编程式消息框用） */
export const elementLocale: ComputedRef<Language> = computed(() => elementLanguage.value)

/** 当前界面语言 */
export function currentLocale(): AppLocale {
  return i18n.global.locale.value
}

/** 当前界面语言的只读响应式引用（切换语言请调用 setLocale） */
export function useLocaleRef(): ComputedRef<AppLocale> {
  return computed(() => i18n.global.locale.value)
}

/** 交给 Intl（日期、数字、相对时间格式化）的语言标签 */
export function intlLocale(): string {
  return currentLocale() === 'en' ? 'en' : 'zh-CN'
}

/** 是否为支持的语言 */
export function isAppLocale(value: unknown): value is AppLocale {
  return LOCALES.includes(value as AppLocale)
}

/**
 * 切换界面语言，立即生效、不刷新页面。
 * @param locale 目标语言
 * @param opts.persist 是否写入本机偏好 conduit.ui（缺省 true）；启动初始化与测试传 false（ui store 的 locale 仍同步）
 */
export function setLocale(locale: AppLocale, opts: { persist?: boolean } = {}): void {
  i18n.global.locale.value = locale
  document.documentElement.lang = locale
  elementLanguage.value = locale === 'en' ? elEn : elZhCn
  setAcceptLanguage(locale)
  // ui store 也持有 locale（其他偏好写回时会一并写入）：不论是否持久化都同步，以免之后写回旧语言
  if (getActivePinia()) {
    useUiStore().locale = locale
  }
  if (opts.persist ?? true) {
    savePrefs({ ...loadPrefs(), locale })
  }
}

/** 启动时按本机偏好 conduit.ui 的 locale 设置语言（无效或缺失时为中文），不写回偏好 */
export function initLocale(): void {
  const saved = loadPrefs().locale
  setLocale(isAppLocale(saved) ? saved : 'zh-CN', { persist: false })
}

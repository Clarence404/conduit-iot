/**
 * 页面标题状态（与 composables/useBreadcrumb 共用）：详情页对象名称、浏览器标题的拼接规则与 meta 词条键的翻译。
 * 单独成文件是为了让 router/index.ts 维护浏览器标题时不依赖 useBreadcrumb 组合式函数（页面测试常整体 mock 它）。
 */
import { ref } from 'vue'
import { t } from '@/i18n'

/** 产品名称：浏览器标题的后缀（「页面名 · Conduit」）与没有页面名时的标题 */
export const APP_NAME = 'Conduit'

/** 当前详情页设置的对象名称（面包屑最后一级、替换标题中的页面名）；没有时为 null */
export const objectName = ref<string | null>(null)

/**
 * 浏览器标签标题：「对象名称 · Conduit」，没有对象名称时「页面名 · Conduit」，都没有时只有 Conduit。
 */
export function documentTitle(pageTitle: string | undefined, name: string | null): string {
  const head = name || pageTitle
  return head ? `${head} · ${APP_NAME}` : APP_NAME
}

/** 把 meta 中的词条键（route.* / breadcrumb.*）翻译为当前语言的文字；没有键时为 undefined */
export function translateMetaKey(key: string | undefined): string | undefined {
  return key ? t(key) : undefined
}

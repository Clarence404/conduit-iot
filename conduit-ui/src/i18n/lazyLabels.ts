/**
 * 把一组枚举值做成「取值时才翻译」的标签表：每个键是一个可枚举 getter，读取时按当前语言取 `<prefix>.<键>`，
 * 因此模块顶层可以导出常量，切换语言后仍是新语言（见 i18n/index.ts 的约定）。
 */
import { t } from '@/i18n'

export function lazyLabels<K extends string>(keys: readonly K[], prefix: string): Record<K, string> {
  const out = {} as Record<K, string>
  for (const key of keys) {
    Object.defineProperty(out, key, { enumerable: true, get: () => t(`${prefix}.${key}`) })
  }
  return out
}

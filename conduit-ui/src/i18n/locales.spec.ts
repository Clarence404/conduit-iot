/** 词条一致性检查：两份词条键路径相同、无空值、英文不含中日韩字符、同键插值占位符相同。 */
import { describe, expect, it } from 'vitest'
import zhCN from '@/locales/zh-CN'
import en from '@/locales/en'

type Tree = { [key: string]: unknown }

/** 递归展开为「键路径 → 文字」；非字符串的叶子原样保留，由 noEmptyValues 报出 */
function flatten(tree: Tree, prefix = ''): Map<string, unknown> {
  const out = new Map<string, unknown>()
  for (const [key, value] of Object.entries(tree)) {
    const path = prefix ? `${prefix}.${key}` : key
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      flatten(value as Tree, path).forEach((v, k) => out.set(k, v))
    } else {
      out.set(path, value)
    }
  }
  return out
}

/** 文字中的具名插值 {name} 集合 */
function placeholders(text: string): string[] {
  return [...new Set([...text.matchAll(/\{\s*(\w+)\s*\}/g)].map((m) => m[1]))].sort()
}

const zh = flatten(zhCN as Tree)
const enFlat = flatten(en as Tree)

describe('locale messages', () => {
  it('sameKeyPaths', () => {
    expect([...enFlat.keys()].sort()).toEqual([...zh.keys()].sort())
  })

  it('noEmptyValues', () => {
    const bad = [...zh, ...enFlat].filter(([, v]) => typeof v !== 'string' || v.trim() === '').map(([k]) => k)
    expect(bad).toEqual([])
  })

  it('englishHasNoCjk', () => {
    const bad = [...enFlat].filter(([, v]) => typeof v === 'string' && /[\u3000-\u303f\u3400-\u4dbf\u4e00-\u9fff\uff00-\uffef]/.test(v)).map(([k]) => k)
    expect(bad).toEqual([])
  })

  it('placeholdersMatch', () => {
    const bad = [...zh]
      .filter(([k, v]) => typeof v === 'string' && typeof enFlat.get(k) === 'string')
      .filter(([k, v]) => placeholders(v as string).join() !== placeholders(enFlat.get(k) as string).join())
      .map(([k]) => k)
    expect(bad).toEqual([])
  })
})

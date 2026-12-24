/**
 * 接入中心文档渲染的链接与锚点规则（V0.7-A 补充：接入中心）。
 * 界面里渲染的是仓库中的两份接入文档原文（device-integration.md、open-api.md，英文版在 docs/en/ 下、文件名相同），文档里的相对链接在界面中没有对应地址，按以下规则改写：
 * 两份接入文档（可带 #锚点）→ 接入中心对应标签；已随构建打包的图片 → 打包后的资源地址；http(s) → 新窗口外链；
 * 其他一切（spec、测试报告、authorization.md、roadmap、javascript: 等）→ 纯文本，不出链接，避免在界面中出现 404 或不安全的链接。
 * 标题锚点与 GitHub 的规则一致，文档之间的 `xxx.md#锚点` 链接在仓库和界面里指向同一个标题。
 */
import reliableUplinkSvg from '../../../docs/images/reliable-uplink.svg?url'

/** 接入中心可从文档链接跳到的标签 */
export type DocTab = 'device' | 'api'

/** 链接改写结果 */
export type DocLink =
  | { kind: 'tab'; tab: DocTab; hash?: string }
  | { kind: 'asset'; url: string }
  | { kind: 'external'; url: string }
  | { kind: 'text' }

/** 文档中引用、随构建打包的图片：文档内相对路径 → 打包后的地址 */
export const DOC_ASSETS: Readonly<Record<string, string>> = {
  'images/reliable-uplink.svg': reliableUplinkSvg,
  // 英文版在 docs/en/ 下，引用同一张图
  '../images/reliable-uplink.svg': reliableUplinkSvg,
}

/** 接入文档文件名 → 标签 */
const DOC_TABS: Record<string, DocTab> = {
  'device-integration.md': 'device',
  'open-api.md': 'api',
}

/** 安全解码锚点；不是合法的百分号编码时原样返回 */
function decode(value: string): string {
  try {
    return decodeURIComponent(value)
  } catch {
    return value
  }
}

/**
 * 改写文档中的一个链接地址。
 * @param href 文档里的原始地址
 * @param assets 已打包图片的映射（缺省 DOC_ASSETS，测试可替换）
 * @returns 跳标签（hash 已解码，无锚点时不带 hash）、打包资源、外链或纯文本
 */
export function rewriteDocLink(href: string, assets: Readonly<Record<string, string>> = DOC_ASSETS): DocLink {
  const value = href.trim()
  if (/^https?:\/\//i.test(value)) return { kind: 'external', url: value }
  const path = value.replace(/^\.\//, '')
  const hashAt = path.indexOf('#')
  const file = hashAt >= 0 ? path.slice(0, hashAt) : path
  const hash = hashAt >= 0 ? decode(path.slice(hashAt + 1)) : ''
  const tab = DOC_TABS[file]
  if (tab) return hash ? { kind: 'tab', tab, hash } : { kind: 'tab', tab }
  if (hashAt < 0 && Object.prototype.hasOwnProperty.call(assets, file)) return { kind: 'asset', url: assets[file] }
  return { kind: 'text' }
}

/**
 * 标题文字 → 锚点 id（GitHub 规则）：转小写，去掉字母、数字、空格、下划线与连字符之外的字符（含中英文标点），空格换成连字符。
 * 同名标题的序号由 createSlugger 追加。
 */
export function headingSlug(text: string): string {
  return text
    .trim()
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s_-]/gu, '')
    .replace(/\s/g, '-')
}

/**
 * 生成一篇文档内唯一的锚点 id（与 GitHub 相同）：第一次出现用 headingSlug 原样；已被占用（同名标题，或某个真实标题本身就叫
 * 「foo-1」）时依次试 -1、-2…，直到没有被占用为止，生成过的 id 都记为已占用。
 * @returns 每篇文档新建一个；调用时传标题文字，返回该标题的 id
 */
export function createSlugger(): (text: string) => string {
  const used = new Set<string>()
  const next = new Map<string, number>()
  return (text) => {
    const base = headingSlug(text)
    let id = base
    let n = next.get(base) ?? 0
    while (used.has(id)) id = `${base}-${++n}`
    next.set(base, n)
    used.add(id)
    return id
  }
}

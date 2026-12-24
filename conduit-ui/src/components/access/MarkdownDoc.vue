<script setup lang="ts">
/**
 * 接入中心的文档渲染（V0.7-A 补充：接入中心）：用 markdown-it 把构建时导入的 Markdown 原文渲染为 HTML。
 * 安全：html 关闭，文档里的原始 HTML（<script>、<img onerror> 等）原样显示为文本；链接只保留两份接入文档（改为跳标签）、
 * 打包图片与 http(s) 外链（新窗口、noopener noreferrer），其余相对链接渲染为纯文本（规则见 utils/docLinks）。
 * h2 / h3 生成与 GitHub 一致的锚点 id（同名追加 -1、-2，且不与已有 id 撞车），宽屏（≥ 1200px）右侧显示只含 h2 的目录，点击滚动到对应标题。
 * 页内滚动：组件占满父元素高度，正文在自己的滚动区（ScrollArea，含「回到顶部」）里滚动，目录一列始终可见、比区域高时单独滚动；
 * 滚动只作用于正文滚动区（不用 scrollIntoView，不连带滚动外层）；滚动时高亮顶部所在章节的目录项（滚到底时高亮最后一项）。
 * 默认插槽放在正文之前、随正文滚动（系统接入页首的「API 密钥」入口）。
 * 跳转锚点 anchor 带 nonce：只在文档处于可见标签（active）时滚动，每个 nonce 只滚动一次——标签切换前收到的锚点等可见后再滚，
 * 同一锚点再次跳转（新 nonce）会再滚一次。
 * 点击跳标签的链接发出 navigate（{ tab, hash }），由接入中心切换标签。渲染异常时显示「说明加载失败，请刷新页面」。
 * 两份说明暂只有中文版：英文界面在顶部显示提示（language.chineseOnlyNotice），中文界面不显示。
 */
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import MarkdownIt, { type Token } from 'markdown-it'
import ScrollArea from './ScrollArea.vue'
import { HEADING_GAP, scrollToElement } from '@/utils/scrollContainer'
import { createSlugger, rewriteDocLink, type DocTab } from '@/utils/docLinks'
import { useLocaleRef } from '@/i18n'

const props = defineProps<{
  /** Markdown 原文 */
  source: string
  /** 需要滚动到的标题：id 与本次跳转的 nonce（同一 id 再次跳转时 nonce 不同） */
  anchor?: { id: string; nonce: number }
  /** 文档所在标签当前是否可见；缺省 true */
  active?: boolean
}>()

const emit = defineEmits<{
  navigate: [target: { tab: DocTab; hash: string | undefined }]
}>()

/** 目录项（只含 h2） */
interface TocItem {
  id: string
  text: string
}

/** markdown-it 实例：不渲染原始 HTML、不自动识别链接、不做排版替换 */
const md = new MarkdownIt({ html: false, linkify: false, typographer: false })

/** 行内 token 的纯文字（文本与行内代码） */
function inlineText(token: Token | undefined): string {
  return (token?.children ?? [])
    .filter((t) => t.type === 'text' || t.type === 'code_inline')
    .map((t) => t.content)
    .join('')
}

/**
 * 改写 token：给 h2 / h3 加锚点 id 并收集目录；按 rewriteDocLink 改写链接与图片。
 * 纯文本链接标记 meta.drop，渲染时去掉 <a> 只留文字；未知图片换成其替代文字。
 */
function transform(tokens: Token[], toc: TocItem[]): void {
  const slug = createSlugger()
  tokens.forEach((token, i) => {
    if (token.type === 'heading_open' && (token.tag === 'h2' || token.tag === 'h3')) {
      const text = inlineText(tokens[i + 1])
      const id = slug(text)
      token.attrSet('id', id)
      if (token.tag === 'h2') toc.push({ id, text })
    }
    if (token.type !== 'inline' || !token.children) return
    const children: Token[] = []
    const dropStack: boolean[] = []
    for (const child of token.children) {
      if (child.type === 'link_open') {
        const link = rewriteDocLink(String(child.attrGet('href') ?? ''))
        const drop = link.kind === 'text'
        dropStack.push(drop)
        if (drop) continue
        if (link.kind === 'tab') {
          child.attrSet('href', '#')
          child.attrSet('data-tab', link.tab)
          if (link.hash) child.attrSet('data-hash', link.hash)
        } else {
          child.attrSet('href', link.url)
          child.attrSet('target', '_blank')
          child.attrSet('rel', 'noopener noreferrer')
        }
      } else if (child.type === 'link_close') {
        if (dropStack.pop()) continue
      } else if (child.type === 'image') {
        const link = rewriteDocLink(String(child.attrGet('src') ?? ''))
        if (link.kind === 'asset' || link.kind === 'external') {
          child.attrSet('src', link.url)
        } else {
          const text = new (child.constructor as typeof Token)('text', '', 0)
          text.content = child.content
          children.push(text)
          continue
        }
      }
      children.push(child)
    }
    token.children = children
  })
}

/** 渲染结果：HTML、目录与是否失败 */
const rendered = computed<{ html: string; toc: TocItem[]; failed: boolean }>(() => {
  try {
    const env = {}
    const tokens = md.parse(props.source, env)
    const toc: TocItem[] = []
    transform(tokens, toc)
    return { html: md.renderer.render(tokens, md.options, env), toc, failed: false }
  } catch {
    return { html: '', toc: [], failed: true }
  }
})

const locale = useLocaleRef()
const body = ref<HTMLElement | null>(null)
const area = ref<InstanceType<typeof ScrollArea> | null>(null)

/** 正文滚动容器 */
function scroller(): HTMLElement | null {
  return area.value?.scroller ?? null
}

/** 当前高亮的目录项 id（缺省第一项） */
const activeId = ref<string | undefined>(undefined)
watch(rendered, (r) => (activeId.value = r.toc[0]?.id), { immediate: true })

/** 本文档内指定 id 的标题 */
function heading(id: string): HTMLElement | undefined {
  return Array.from(body.value?.querySelectorAll<HTMLElement>('h2[id], h3[id]') ?? []).find((el) => el.id === id)
}

/** 滚动正文滚动区到指定 id 的标题，并高亮对应目录项（h3 不在目录里，高亮交给之后的滚动事件） */
function scrollTo(id: string | undefined): void {
  const container = scroller()
  const target = id ? heading(id) : undefined
  if (!container || !target) return
  scrollToElement(container, target)
  if (rendered.value.toc.some((item) => item.id === id)) activeId.value = id
}

/**
 * 目录高亮：取顶部已越过滚动区上边缘（含标题间距与 8 像素容差）的最后一个 h2；滚到底时取最后一项
 * （最后几节可能滚不到顶部）。文档不可见时不计算（隐藏面板的位置都是 0）。
 */
function updateActive(): void {
  const container = scroller()
  const toc = rendered.value.toc
  if (!container || !body.value || !toc.length || props.active === false) return
  if (container.scrollHeight > container.clientHeight && container.scrollTop + container.clientHeight >= container.scrollHeight - 2) {
    activeId.value = toc[toc.length - 1].id
    return
  }
  const limit = container.getBoundingClientRect().top + HEADING_GAP + 8
  let current = toc[0].id
  for (const h of Array.from(body.value.querySelectorAll<HTMLElement>('h2[id]'))) {
    if (h.getBoundingClientRect().top > limit) break
    current = h.id
  }
  activeId.value = current
}

/** 正文点击：跳标签的链接阻止默认跳转并发出 navigate */
function onBodyClick(event: MouseEvent): void {
  const link = (event.target as HTMLElement | null)?.closest?.('a[data-tab]') as HTMLAnchorElement | null
  if (!link) return
  event.preventDefault()
  emit('navigate', { tab: link.dataset.tab as DocTab, hash: link.dataset.hash })
}

/** 已滚动过的锚点 nonce：每次跳转只滚动一次 */
let scrolledNonce: number | null = null

/** 有未处理的锚点且文档可见时，等本轮渲染（标签显示）完成后滚动 */
function scrollToPendingAnchor(): void {
  const anchor = props.anchor
  if (!anchor || props.active === false || anchor.nonce === scrolledNonce) return
  scrolledNonce = anchor.nonce
  void nextTick(() => scrollTo(anchor.id))
}

onMounted(() => {
  updateActive()
  scrollToPendingAnchor()
})
watch(() => [props.anchor, props.active], scrollToPendingAnchor)
</script>

<template>
  <div class="markdown-doc">
    <ScrollArea ref="area" class="doc-column" @scroll="updateActive">
      <el-alert v-if="locale === 'en'" class="doc-notice" data-test="chinese-only" type="info" :closable="false" show-icon :title="$t('language.chineseOnlyNotice')" />
      <slot />
      <div v-if="rendered.failed" class="doc-error" role="alert">{{ $t('access.docFailed') }}</div>
      <!-- html 已关闭、链接已按白名单改写，v-html 不会执行文档中的原始 HTML -->
      <!-- eslint-disable-next-line vue/no-v-html -->
      <article v-else ref="body" class="doc-body" data-test="doc-body" @click="onBodyClick" v-html="rendered.html" />
    </ScrollArea>
    <nav v-if="!rendered.failed && rendered.toc.length" class="doc-toc" data-test="doc-toc" :aria-label="$t('access.toc')">
      <div class="toc-title">{{ $t('access.toc') }}</div>
      <a
        v-for="item in rendered.toc"
        :key="item.id"
        class="toc-item"
        :class="{ active: item.id === activeId }"
        :aria-current="item.id === activeId ? 'location' : undefined"
        data-test="toc-item"
        href="#"
        @click.prevent="scrollTo(item.id)"
      >
        {{ item.text }}
      </a>
    </nav>
  </div>
</template>

<style scoped>
.doc-notice {
  margin-bottom: var(--cd-space-3);
}
.doc-error {
  padding: var(--cd-space-5);
  text-align: center;
  color: var(--el-color-danger);
}
.markdown-doc {
  display: flex;
  gap: var(--cd-space-5);
  height: 100%;
  min-height: 0;
}
.doc-column {
  flex: 1;
  min-width: 0;
}
.doc-body {
  padding-right: var(--cd-space-2);
  color: var(--el-text-color-primary);
  line-height: 1.75;
  font-size: 14px;
}
.doc-toc {
  display: none;
  flex: 0 0 220px;
  align-self: flex-start;
  max-height: 100%;
  overflow-y: auto;
  padding-left: var(--cd-space-3);
  border-left: 1px solid var(--el-border-color-lighter);
}
/* 宽屏才显示目录 */
@media (min-width: 1200px) {
  .doc-toc {
    display: block;
  }
}
.toc-title {
  font-size: 13px;
  color: var(--el-text-color-secondary);
  margin-bottom: var(--cd-space-2);
}
.toc-item {
  display: block;
  margin-left: calc(-1 * var(--cd-space-3) - 1px);
  padding: var(--cd-space-1) 0 var(--cd-space-1) var(--cd-space-3);
  border-left: 2px solid transparent;
  font-size: 13px;
  color: var(--el-text-color-regular);
  text-decoration: none;
}
.toc-item:hover {
  color: var(--el-color-primary);
}
/* 当前章节：主色文字 + 左侧主色竖线（深色主题下主色同样可读） */
.toc-item.active {
  color: var(--el-color-primary);
  font-weight: 600;
  border-left-color: var(--el-color-primary);
}
.doc-body :deep(h1) {
  font-size: 22px;
  margin: 0 0 var(--cd-space-4);
}
.doc-body :deep(h2) {
  font-size: 18px;
  margin: var(--cd-space-5) 0 var(--cd-space-3);
  padding-bottom: var(--cd-space-2);
  border-bottom: 1px solid var(--el-border-color-lighter);
  scroll-margin-top: var(--cd-space-4);
}
.doc-body :deep(h3) {
  font-size: 15px;
  margin: var(--cd-space-4) 0 var(--cd-space-2);
  scroll-margin-top: var(--cd-space-4);
}
.doc-body :deep(a) {
  color: var(--el-color-primary);
}
.doc-body :deep(code) {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  font-size: 12.5px;
  padding: 1px 4px;
  border-radius: var(--el-border-radius-small);
  background: var(--el-fill-color-light);
  color: var(--el-text-color-primary);
}
.doc-body :deep(pre) {
  overflow-x: auto;
  padding: var(--cd-space-3);
  border-radius: var(--el-border-radius-base);
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  line-height: 1.5;
}
.doc-body :deep(pre code) {
  padding: 0;
  background: transparent;
}
.doc-body :deep(table) {
  border-collapse: collapse;
  margin: var(--cd-space-3) 0;
  display: block;
  overflow-x: auto;
}
.doc-body :deep(th),
.doc-body :deep(td) {
  border: 1px solid var(--el-border-color);
  padding: var(--cd-space-1) var(--cd-space-3);
  text-align: left;
  vertical-align: top;
}
.doc-body :deep(th) {
  background: var(--el-fill-color-light);
}
.doc-body :deep(blockquote) {
  margin: var(--cd-space-3) 0;
  padding: var(--cd-space-2) var(--cd-space-3);
  border-left: 3px solid var(--el-color-primary-light-5);
  background: var(--el-fill-color-lighter);
  color: var(--el-text-color-regular);
}
.doc-body :deep(img) {
  max-width: 100%;
}
</style>

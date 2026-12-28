/**
 * MarkdownDoc 组件测试：markdown-it 渲染（不执行原始 HTML）、h2 / h3 锚点与只含 h2 的目录、点击目录滚动、
 * 滚动只作用于正文滚动区、滚动时目录高亮当前章节、滚过 150 像素显示「回到顶部」，
 * 两份接入文档之间的链接发出 navigate、仓库内链接成为纯文本、外链新窗口、图片换成构建资源、anchor 变化时滚动；接入中心实际渲染的两份文档能渲染出各自的标题。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import MarkdownDoc from './MarkdownDoc.vue'
import deviceDoc from '../../../../docs/guides/zh/device-integration.md?raw'
import apiDoc from '../../../../docs/guides/zh/open-api.md?raw'
import deviceDocEn from '../../../../docs/guides/en/device-integration.md?raw'
import apiDocEn from '../../../../docs/guides/en/open-api.md?raw'
import { DOC_ASSETS, headingSlug } from '@/utils/docLinks'
import { setLocale } from '@/i18n'
import { stubScrollGeometry } from '@/test/scrollGeometry'

const mounted: VueWrapper[] = []
function render(source: string, anchor?: { id: string; nonce: number }, active = true) {
  const wrapper = mount(MarkdownDoc, { props: { source, anchor, active }, global: { plugins: [ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  return wrapper
}
let geo: ReturnType<typeof stubScrollGeometry>
beforeEach(() => {
  geo = stubScrollGeometry()
})
afterEach(() => {
  mounted.splice(0).forEach((w) => w.unmount())
  geo.restore()
  vi.restoreAllMocks()
})

/** 每次滚动的目标标题 id（都必须作用于正文滚动区） */
function scrolledTo(wrapper: VueWrapper): (string | undefined)[] {
  const area = wrapper.find('[data-test="scroll-area"]').element
  return geo.calls.map((c) => {
    expect(c.container).toBe(area)
    return geo.headingId(c)
  })
}

const SAMPLE = `# 标题

## 1. 第一节

正文，见[第二节](device-integration.md#2-第二节)、[系统接入](open-api.md)、[spec](../../superpowers/specs/x.md)、[授权说明](../../reference/authorization.md)、[外链](https://example.com/)。

### 1.1 小节

## 2. 第二节

| 列 | 值 |
|---|---|
| a | \`b\` |

## 2. 第二节

![示意图](../../images/reliable-uplink.svg)
`

describe('MarkdownDoc', () => {
  it('rawHtmlEscaped', () => {
    const wrapper = render('## 安全\n\n<script>window.__xss = 1</script>\n\n<img src=x onerror="window.__xss = 2">\n\n[点我](javascript:alert(1))')
    expect(wrapper.find('script').exists()).toBe(false)
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('<script>window.__xss = 1</script>')
    expect(wrapper.text()).toContain('<img src=x onerror="window.__xss = 2">')
    expect(wrapper.find('[data-test="doc-body"] a').exists()).toBe(false)
    expect((window as unknown as { __xss?: number }).__xss).toBeUndefined()
  })

  it('gives h2 / h3 stable ids, numbering duplicates, and lists only h2 in the outline', () => {
    const wrapper = render(SAMPLE)
    const body = wrapper.find('[data-test="doc-body"]')
    expect(body.find('h2').attributes('id')).toBe('1-第一节')
    expect(body.find('h3').attributes('id')).toBe('11-小节')
    expect(body.findAll('h2').map((h) => h.attributes('id'))).toEqual(['1-第一节', '2-第二节', '2-第二节-1'])
    expect(body.find('h1').attributes('id')).toBeUndefined()
    expect(wrapper.findAll('[data-test="toc-item"]').map((a) => a.text())).toEqual(['1. 第一节', '2. 第二节', '2. 第二节'])
  })

  it('scrolls the document scroll area (not the page) to the heading when an outline item is clicked', async () => {
    const intoView = vi.fn()
    Element.prototype.scrollIntoView = intoView
    const wrapper = render(SAMPLE)
    await wrapper.findAll('[data-test="toc-item"]')[1].trigger('click')
    expect(scrolledTo(wrapper)).toEqual(['2-第二节'])
    expect(intoView).not.toHaveBeenCalled()
  })

  it('highlights the outline item of the section at the top of the scroll area', async () => {
    const wrapper = render(SAMPLE)
    const active = () => wrapper.findAll('[data-test="toc-item"]').filter((a) => a.classes('active')).map((a) => a.text())
    expect(active()).toEqual(['1. 第一节'])
    const area = wrapper.find('[data-test="scroll-area"]').element
    // 标题顶部：1-第一节 100、1.1 小节 200、2-第二节 300、2-第二节-1 400
    geo.scroll(area, 290)
    await flushPromises()
    expect(active()).toEqual(['2. 第二节'])
    expect(wrapper.find('.toc-item.active').attributes('aria-current')).toBe('location')
    geo.scroll(area, 250)
    await flushPromises()
    expect(active()).toEqual(['1. 第一节'])
    geo.scroll(area, 500)
    await flushPromises()
    expect(wrapper.findAll('.toc-item.active')).toHaveLength(1)
    expect(wrapper.findAll('[data-test="toc-item"]')[2].classes('active')).toBe(true)
  })

  it('shows 回到顶部 after scrolling down and scrolls the area back to the top', async () => {
    const wrapper = render(SAMPLE)
    const button = () => wrapper.find('[data-test="back-to-top"]')
    expect(button().isVisible()).toBe(false)
    const area = wrapper.find('[data-test="scroll-area"]').element
    geo.scroll(area, 100)
    await flushPromises()
    expect(button().isVisible()).toBe(false)
    geo.scroll(area, 400)
    await flushPromises()
    expect(button().isVisible()).toBe(true)
    expect(button().attributes('aria-label')).toBe('回到顶部')
    await button().trigger('click')
    await flushPromises()
    expect(geo.calls.at(-1)).toEqual({ container: area, top: 0 })
    expect(button().isVisible()).toBe(false)
  })

  it('emits navigate for links to the integration docs and renders other repository links as text', async () => {
    const wrapper = render(SAMPLE)
    const links = wrapper.findAll('[data-test="doc-body"] a')
    expect(links.map((a) => a.text())).toEqual(['第二节', '系统接入', '外链'])
    await links[0].trigger('click')
    await links[1].trigger('click')
    expect(wrapper.emitted('navigate')).toEqual([[{ tab: 'device', hash: '2-第二节' }], [{ tab: 'api', hash: undefined }]])
    expect(wrapper.text()).toContain('spec')
    expect(wrapper.text()).toContain('授权说明')
    const external = links[2]
    expect(external.attributes('href')).toBe('https://example.com/')
    expect(external.attributes('target')).toBe('_blank')
    expect(external.attributes('rel')).toBe('noopener noreferrer')
  })

  it('shows the bundled image for ../../images/reliable-uplink.svg', () => {
    const wrapper = render(SAMPLE)
    const img = wrapper.find('[data-test="doc-body"] img')
    expect(img.attributes('alt')).toBe('示意图')
    expect(img.attributes('src')).toBe(DOC_ASSETS['../../images/reliable-uplink.svg'])
    expect(img.attributes('src')).not.toBe('../../images/reliable-uplink.svg')
  })

  it('renders an unknown image as its alt text', () => {
    const wrapper = render('![架构图](images/architecture.svg)')
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('架构图')
  })

  it('scrolls to the anchor given on mount and when it changes', async () => {
    const wrapper = render(SAMPLE, { id: '2-第二节', nonce: 1 })
    await flushPromises()
    expect(scrolledTo(wrapper).at(-1)).toBe('2-第二节')
    await wrapper.setProps({ anchor: { id: '1-第一节', nonce: 2 } })
    await flushPromises()
    expect(scrolledTo(wrapper).at(-1)).toBe('1-第一节')
  })

  it('waits until the document is active before scrolling to a pending anchor', async () => {
    const wrapper = render(SAMPLE, undefined, false)
    await wrapper.setProps({ anchor: { id: '2-第二节', nonce: 1 } })
    await flushPromises()
    expect(geo.calls).toHaveLength(0)
    await wrapper.setProps({ active: true })
    await flushPromises()
    expect(scrolledTo(wrapper)).toEqual(['2-第二节'])
  })

  it('scrolls again when the same anchor comes with a new nonce, but not for the same nonce', async () => {
    const wrapper = render(SAMPLE, { id: '2-第二节', nonce: 1 })
    await flushPromises()
    expect(scrolledTo(wrapper)).toEqual(['2-第二节'])
    await wrapper.setProps({ active: false })
    await wrapper.setProps({ active: true })
    await flushPromises()
    expect(geo.calls).toHaveLength(1)
    await wrapper.setProps({ anchor: { id: '2-第二节', nonce: 2 } })
    await flushPromises()
    expect(scrolledTo(wrapper)).toEqual(['2-第二节', '2-第二节'])
  })

  it('renders both integration docs with their sections, and the image of the device doc', () => {
    const device = render(deviceDoc)
    expect(device.findAll('[data-test="toc-item"]').length).toBeGreaterThan(10)
    expect(device.find('[id="4-上报格式"]').exists()).toBe(true)
    expect(device.find('[data-test="doc-body"] img').attributes('src')).toBe(DOC_ASSETS['../../images/reliable-uplink.svg'])
    const api = render(apiDoc)
    expect(api.findAll('[data-test="toc-item"]').length).toBeGreaterThan(5)
    expect(api.find('[data-test="doc-body"] h1').exists()).toBe(true)
  })

  it('every link between the two docs points at a heading that exists', () => {
    const ids = {
      device: new Set(render(deviceDoc).findAll('h2, h3').map((h) => h.attributes('id'))),
      api: new Set(render(apiDoc).findAll('h2, h3').map((h) => h.attributes('id'))),
    }
    const pattern = /\]\((?:\.\/)?(device-integration|open-api)\.md#([^)]+)\)/g
    for (const source of [deviceDoc, apiDoc]) {
      for (const m of source.matchAll(pattern)) {
        const set = m[1] === 'device-integration' ? ids.device : ids.api
        expect(set.has(decodeURIComponent(m[2])), m[0]).toBe(true)
      }
    }
    expect(headingSlug('4. 上报格式')).toBe('4-上报格式')
  })

  it('shows the English outline title in English', () => {
    setLocale('en', { persist: false })
    const wrapper = render(SAMPLE)
    expect(wrapper.find('.toc-title').text()).toBe('On this page')
  })
})

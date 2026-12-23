/**
 * MarkdownDoc 组件测试：markdown-it 渲染（不执行原始 HTML）、h2 / h3 锚点与只含 h2 的目录、点击目录滚动、
 * 两份接入文档之间的链接发出 navigate、仓库内链接成为纯文本、外链新窗口、图片换成构建资源、anchor 变化时滚动；接入中心实际渲染的两份文档能渲染出各自的标题。
 */
import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import MarkdownDoc from './MarkdownDoc.vue'
import deviceDoc from '../../../../docs/device-integration.md?raw'
import apiDoc from '../../../../docs/open-api.md?raw'
import { DOC_ASSETS, headingSlug } from '@/utils/docLinks'
import { setLocale } from '@/i18n'

const mounted: VueWrapper[] = []
function render(source: string, anchor?: { id: string; nonce: number }, active = true) {
  const wrapper = mount(MarkdownDoc, { props: { source, anchor, active }, global: { plugins: [ElementPlus] }, attachTo: document.body })
  mounted.push(wrapper)
  return wrapper
}
afterEach(() => {
  mounted.splice(0).forEach((w) => w.unmount())
  vi.restoreAllMocks()
})

const SAMPLE = `# 标题

## 1. 第一节

正文，见[第二节](device-integration.md#2-第二节)、[系统接入](open-api.md)、[spec](superpowers/specs/x.md)、[授权说明](authorization.md)、[外链](https://example.com/)。

### 1.1 小节

## 2. 第二节

| 列 | 值 |
|---|---|
| a | \`b\` |

## 2. 第二节

![示意图](images/reliable-uplink.svg)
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

  it('scrolls to the heading when an outline item is clicked', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const wrapper = render(SAMPLE)
    await wrapper.findAll('[data-test="toc-item"]')[1].trigger('click')
    expect(scroll).toHaveBeenCalledTimes(1)
    expect((scroll.mock.contexts[0] as HTMLElement).id).toBe('2-第二节')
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

  it('shows the bundled image for images/reliable-uplink.svg', () => {
    const wrapper = render(SAMPLE)
    const img = wrapper.find('[data-test="doc-body"] img')
    expect(img.attributes('alt')).toBe('示意图')
    expect(img.attributes('src')).toBe(DOC_ASSETS['images/reliable-uplink.svg'])
    expect(img.attributes('src')).not.toBe('images/reliable-uplink.svg')
  })

  it('renders an unknown image as its alt text', () => {
    const wrapper = render('![架构图](images/architecture.svg)')
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('架构图')
  })

  it('scrolls to the anchor given on mount and when it changes', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const wrapper = render(SAMPLE, { id: '2-第二节', nonce: 1 })
    await flushPromises()
    expect((scroll.mock.contexts.at(-1) as HTMLElement).id).toBe('2-第二节')
    await wrapper.setProps({ anchor: { id: '1-第一节', nonce: 2 } })
    await flushPromises()
    expect((scroll.mock.contexts.at(-1) as HTMLElement).id).toBe('1-第一节')
  })

  it('waits until the document is active before scrolling to a pending anchor', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const wrapper = render(SAMPLE, undefined, false)
    await wrapper.setProps({ anchor: { id: '2-第二节', nonce: 1 } })
    await flushPromises()
    expect(scroll).not.toHaveBeenCalled()
    await wrapper.setProps({ active: true })
    await flushPromises()
    expect(scroll).toHaveBeenCalledTimes(1)
    expect((scroll.mock.contexts[0] as HTMLElement).id).toBe('2-第二节')
  })

  it('scrolls again when the same anchor comes with a new nonce, but not for the same nonce', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const wrapper = render(SAMPLE, { id: '2-第二节', nonce: 1 })
    await flushPromises()
    expect(scroll).toHaveBeenCalledTimes(1)
    await wrapper.setProps({ active: false })
    await wrapper.setProps({ active: true })
    await flushPromises()
    expect(scroll).toHaveBeenCalledTimes(1)
    await wrapper.setProps({ anchor: { id: '2-第二节', nonce: 2 } })
    await flushPromises()
    expect(scroll).toHaveBeenCalledTimes(2)
    expect((scroll.mock.contexts[1] as HTMLElement).id).toBe('2-第二节')
  })

  it('renders both integration docs with their sections, and the image of the device doc', () => {
    const device = render(deviceDoc)
    expect(device.findAll('[data-test="toc-item"]').length).toBeGreaterThan(10)
    expect(device.find('[id="4-上报格式"]').exists()).toBe(true)
    expect(device.find('[data-test="doc-body"] img').attributes('src')).toBe(DOC_ASSETS['images/reliable-uplink.svg'])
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

  it('shows the Chinese-only notice and English outline title in English', () => {
    setLocale('en', { persist: false })
    const wrapper = render(SAMPLE)
    expect(wrapper.find('[data-test="chinese-only"]').text()).toBe('This guide is currently available in Chinese only.')
    expect(wrapper.find('.toc-title').text()).toBe('On this page')
  })
})

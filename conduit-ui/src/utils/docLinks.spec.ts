/** docLinks 单元测试：接入中心渲染文档时的链接改写（两份接入文档 → 标签、已知图片 → 资源、http(s) → 外链、其余仓库内链接 → 纯文本）与标题锚点 */
import { describe, expect, it } from 'vitest'
import { createSlugger, headingSlug, rewriteDocLink } from './docLinks'

const ASSETS = { '../../images/reliable-uplink.svg': '/assets/reliable-uplink-abc.svg' }

describe('rewriteDocLink', () => {
  it('maps the two integration docs to their tabs, keeping the decoded anchor', () => {
    expect(rewriteDocLink('device-integration.md', ASSETS)).toEqual({ kind: 'tab', tab: 'device' })
    expect(rewriteDocLink('device-integration.md#6-接收平台指令', ASSETS)).toEqual({ kind: 'tab', tab: 'device', hash: '6-接收平台指令' })
    expect(rewriteDocLink('./open-api.md#7-openapi-%E6%96%87%E6%A1%A3', ASSETS)).toEqual({ kind: 'tab', tab: 'api', hash: '7-openapi-文档' })
  })

  it('maps known images to the bundled asset and unknown images to text', () => {
    expect(rewriteDocLink('../../images/reliable-uplink.svg', ASSETS)).toEqual({ kind: 'asset', url: '/assets/reliable-uplink-abc.svg' })
    expect(rewriteDocLink('../../images/architecture.svg', ASSETS)).toEqual({ kind: 'text' })
  })

  it('opens http(s) links as external', () => {
    expect(rewriteDocLink('https://mqtt.org/', ASSETS)).toEqual({ kind: 'external', url: 'https://mqtt.org/' })
    expect(rewriteDocLink('http://example.com/a', ASSETS)).toEqual({ kind: 'external', url: 'http://example.com/a' })
  })

  it('renders repository-internal links as text', () => {
    for (const href of [
      '../../superpowers/specs/2026-12-23-conduit-v0.7a-open-api-design.md',
      '../../test-reports/2026-12-04-v0.4c-ota.md',
      '../../reference/authorization.md',
      '../../roadmap-saas.md#v07',
      '../../../CLAUDE.md',
      'javascript:alert(1)',
      'mailto:a@b.c',
      '#local',
      '',
    ]) {
      expect(rewriteDocLink(href, ASSETS)).toEqual({ kind: 'text' })
    }
  })
})

describe('createSlugger', () => {
  it('numbers duplicates without colliding with headings that already end in -N', () => {
    const slug = createSlugger()
    expect(['foo', 'foo-1', 'foo'].map(slug)).toEqual(['foo', 'foo-1', 'foo-2'])
    const other = createSlugger()
    expect(['foo', 'foo', 'foo-1'].map(other)).toEqual(['foo', 'foo-1', 'foo-1-1'])
    const third = createSlugger()
    expect(['2. 第二节', '2. 第二节', '2. 第二节'].map(third)).toEqual(['2-第二节', '2-第二节-1', '2-第二节-2'])
  })
})

describe('headingSlug', () => {
  it('follows the GitHub style used by links between the docs', () => {
    expect(headingSlug('6. 接收平台指令')).toBe('6-接收平台指令')
    expect(headingSlug('7. 设备影子（期望属性）')).toBe('7-设备影子期望属性')
    expect(headingSlug('4.1 扁平 JSON')).toBe('41-扁平-json')
    expect(headingSlug('6.4 示例（paho-mqtt 2.x）')).toBe('64-示例paho-mqtt-2x')
  })
})

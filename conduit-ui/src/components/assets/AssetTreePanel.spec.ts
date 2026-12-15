/**
 * AssetTreePanel 组件测试（V0.6-A spec 3.3）：节点显示含后代的设备数（占位项目不显示）、按 v-model 解析选中节点（名称、类型、祖先路径）、
 * 占位项目解析为 null、加载失败可重试。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus from 'element-plus'
import AssetTreePanel from './AssetTreePanel.vue'
import { organizationApi } from '@/api/organization'
import type { OrgNodeType, OrgTreeNode } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import { settle } from '@/test/viewTestUtils'

vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn() },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))

function node(type: OrgNodeType, code: string, count: number, children: OrgTreeNode[] = [], accessible = true): OrgTreeNode {
  return { type, code, name: `名称-${code}`, accessible, deviceCount: accessible ? count : null, directDeviceCount: accessible ? 0 : null, children }
}

const TREE = [
  node('PROJECT', 'p1', 12, [node('SITE', 's1', 5, [node('ASSET', 'a1', 3)])]),
  node('PROJECT', 'p2', 0, [node('SITE', 's2', 4)], false),
]

function mountPanel(modelValue: string | null) {
  return mount(AssetTreePanel, { props: { modelValue }, global: { plugins: [ElementPlus] }, attachTo: document.body })
}

describe('AssetTreePanel', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    invalidateOrgTree()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: TREE, nodeCount: 5 })
  })

  it('shows device counts, none for the placeholder project', async () => {
    const wrapper = mountPanel(null)
    await settle()
    const contents = wrapper.findAll('.el-tree-node__content')
    const p1 = contents.find((c) => c.text().includes('名称-p1'))!
    expect(p1.find('[data-test="node-count"]').text()).toBe('12')
    const s1 = contents.find((c) => c.text().includes('名称-s1'))!
    expect(s1.find('[data-test="node-count"]').text()).toBe('5')
    const p2 = contents.find((c) => c.text().includes('名称-p2'))!
    expect(p2.find('[data-test="node-count"]').exists()).toBe(false)
    expect(wrapper.emitted('resolve')!.at(-1)).toEqual([null])
    wrapper.unmount()
  })

  it('resolves the selected node with its ancestor path, and the placeholder to null', async () => {
    const wrapper = mountPanel('ASSET:a1')
    await settle()
    expect(wrapper.emitted('resolve')!.at(-1)).toEqual([
      { ref: { type: 'ASSET', code: 'a1' }, type: 'ASSET', name: '名称-a1', path: ['名称-p1', '名称-s1'] },
    ])
    await wrapper.setProps({ modelValue: 'PROJECT:p2' })
    await settle()
    expect(wrapper.emitted('resolve')!.at(-1)).toEqual([null])
    await wrapper.setProps({ modelValue: 'SITE:no-such' })
    await settle()
    expect(wrapper.emitted('resolve')!.at(-1)).toEqual([null])
    wrapper.unmount()
  })

  it('shows a retry when the tree fails to load', async () => {
    vi.mocked(organizationApi.tree).mockRejectedValueOnce(new Error('网络错误'))
    const wrapper = mountPanel(null)
    await settle()
    expect(wrapper.text()).toContain('组织树加载失败')
    await wrapper.findAll('button').find((b) => b.text() === '重试')!.trigger('click')
    await settle()
    expect(organizationApi.tree).toHaveBeenCalledTimes(2)
    expect(wrapper.find('.el-tree').exists()).toBe(true)
    wrapper.unmount()
  })
})

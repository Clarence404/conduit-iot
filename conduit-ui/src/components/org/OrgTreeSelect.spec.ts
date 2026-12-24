/**
 * OrgTreeSelect 组件测试（V0.6-A spec 3.5）：占位项目与不可选层级 disabled 但可展开、限定站点只列其资产、
 * 「全租户」项发出 {type:'TENANT'}、TREE_TOO_LARGE 时改为远程搜索、同一页面多个实例只请求一次树。
 */
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import ElementPlus, { ElSelect, ElTreeSelect } from 'element-plus'
import { AxiosError, type AxiosResponse } from 'axios'
import OrgTreeSelect from './OrgTreeSelect.vue'
import { assetApi, organizationApi, projectApi, siteApi } from '@/api/organization'
import type { OrgNodeType, OrgRef, OrgTreeNode } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import { settle } from '@/test/viewTestUtils'
import { setLocale } from '@/i18n'

vi.mock('@/api/organization', () => ({
  organizationApi: { tree: vi.fn() },
  projectApi: { list: vi.fn() },
  siteApi: { list: vi.fn() },
  assetApi: { list: vi.fn() },
}))

function node(type: OrgNodeType, code: string, children: OrgTreeNode[] = [], accessible = true): OrgTreeNode {
  return { type, code, name: `名称-${code}`, accessible, deviceCount: accessible ? 1 : null, directDeviceCount: accessible ? 0 : null, children }
}

/** 一个可访问项目（站点 s1 下资产 a1 → a1-1）+ 一个占位项目（站点 s2 下资产 a2） */
const TREE: OrgTreeNode[] = [
  node('PROJECT', 'p1', [node('SITE', 's1', [node('ASSET', 'a1', [node('ASSET', 'a1-1')])])]),
  node('PROJECT', 'p2', [node('SITE', 's2', [node('ASSET', 'a2')])], false),
]

/** 组件内部状态（测试只读） */
interface TreeOption { value: string; label: string; disabled: boolean; children: TreeOption[] }
interface Vm {
  mode: string
  treeData: TreeOption[]
  searchOptions: { value: string; label: string }[]
  search: (q: string) => Promise<void>
}

function mountSelect(props: { modelValue?: OrgRef | null; levels: OrgNodeType[]; allowTenant?: boolean; site?: string }) {
  return mount(OrgTreeSelect, {
    props: { modelValue: null, ...props },
    global: { plugins: [ElementPlus] },
  })
}

function find(options: TreeOption[], value: string): TreeOption | undefined {
  for (const o of options) {
    if (o.value === value) return o
    const hit = find(o.children, value)
    if (hit) return hit
  }
  return undefined
}

describe('OrgTreeSelect', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    invalidateOrgTree()
    vi.mocked(organizationApi.tree).mockResolvedValue({ nodes: TREE, nodeCount: 7 })
  })

  it('placeholderProjectDisabledButExpandable', async () => {
    const wrapper = mountSelect({ levels: ['PROJECT', 'SITE', 'ASSET'] })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    const placeholder = find(vm.treeData, 'PROJECT:p2')!
    expect(placeholder.disabled).toBe(true)
    expect(placeholder.children.map((c) => c.value)).toEqual(['SITE:s2'])
    expect(find(vm.treeData, 'SITE:s2')!.disabled).toBe(false)
    expect(find(vm.treeData, 'PROJECT:p1')!.disabled).toBe(false)
  })

  it('levelsRestrictSelection', async () => {
    const wrapper = mountSelect({ levels: ['SITE'] })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    expect(find(vm.treeData, 'PROJECT:p1')!.disabled).toBe(true)
    expect(find(vm.treeData, 'SITE:s1')!.disabled).toBe(false)
    expect(find(vm.treeData, 'ASSET:a1')!.disabled).toBe(true)
    expect(find(vm.treeData, 'ASSET:a1-1')!.disabled).toBe(true)
  })

  it('siteRestrictionListsOnlyItsAssets', async () => {
    const wrapper = mountSelect({ levels: ['ASSET'], site: 's1' })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    expect(vm.treeData.map((o) => o.value)).toEqual(['ASSET:a1'])
    expect(vm.treeData[0].children.map((o) => o.value)).toEqual(['ASSET:a1-1'])
    expect(find(vm.treeData, 'SITE:s2')).toBeUndefined()
    expect(find(vm.treeData, 'PROJECT:p1')).toBeUndefined()
  })

  it('tenantOptionEmitsTenantRef', async () => {
    const wrapper = mountSelect({ levels: ['PROJECT', 'SITE'], allowTenant: true })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    expect(vm.treeData[0]).toMatchObject({ value: 'TENANT', label: '全租户', disabled: false })

    wrapper.findComponent(ElTreeSelect).vm.$emit('update:modelValue', 'TENANT')
    wrapper.findComponent(ElTreeSelect).vm.$emit('update:modelValue', 'SITE:s1')
    wrapper.findComponent(ElTreeSelect).vm.$emit('update:modelValue', '')
    expect(wrapper.emitted('update:modelValue')).toEqual([[{ type: 'TENANT' }], [{ type: 'SITE', code: 's1' }], [null]])
  })

  it('treeTooLargeSwitchesToSearch', async () => {
    vi.mocked(organizationApi.tree).mockRejectedValue(
      new AxiosError('too large', 'ERR_BAD_REQUEST', undefined, undefined, {
        status: 400,
        data: { code: 'TREE_TOO_LARGE', detail: '组织树过大' },
      } as AxiosResponse),
    )
    vi.mocked(projectApi.list).mockResolvedValue([
      { code: 'p1', name: '西北光伏', customerCode: null, status: 'ACTIVE', systemDefault: false, createdAt: '' },
    ])
    vi.mocked(siteApi.list).mockResolvedValue([
      { code: 's1', name: '西北光伏东区', projectCode: 'p1', timezone: 'Asia/Shanghai', status: 'ACTIVE', systemDefault: false, createdAt: '' },
      { code: 's2', name: '华东变电站', projectCode: 'p2', timezone: 'Asia/Shanghai', status: 'ACTIVE', systemDefault: false, createdAt: '' },
    ])
    vi.mocked(assetApi.list).mockResolvedValue([
      { code: 'a1', name: '东区设备区', siteCode: 's1', parentCode: null, type: 'AREA', status: 'ACTIVE', createdAt: '' },
    ])
    const wrapper = mountSelect({ levels: ['SITE', 'ASSET'] })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    expect(vm.mode).toBe('search')
    expect(wrapper.findComponent(ElTreeSelect).exists()).toBe(false)
    expect(wrapper.findComponent(ElSelect).exists()).toBe(true)

    await vm.search('东区')
    // 项目不在可选层级内；按名称或编码命中
    expect(vm.searchOptions.map((o) => o.value)).toEqual(['SITE:s1', 'ASSET:a1'])
    await vm.search('s2')
    expect(vm.searchOptions.map((o) => o.value)).toEqual(['SITE:s2'])
    expect(projectApi.list).toHaveBeenCalledTimes(0)
    expect(siteApi.list).toHaveBeenCalledTimes(1)

    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', 'SITE:s2')
    expect(wrapper.emitted('update:modelValue')).toEqual([[{ type: 'SITE', code: 's2' }]])
  })

  it('clears an asset value that is outside the new site', async () => {
    const wrapper = mountSelect({ levels: ['ASSET'], site: 's1', modelValue: { type: 'ASSET', code: 'a1-1' } })
    await settle()
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()

    await wrapper.setProps({ site: 's2' })
    await settle()
    expect(wrapper.emitted('update:modelValue')).toEqual([[null]])

    // 值改为 s2 下的资产（父组件回写），再切回 s1：a2 不在 s1，清空；切到 s2 时 a2 在站内，不发出
    await wrapper.setProps({ modelValue: { type: 'ASSET', code: 'a2' } })
    await wrapper.setProps({ site: 's1' })
    await settle()
    expect(wrapper.emitted('update:modelValue')).toEqual([[null], [null]])
    await wrapper.setProps({ site: 's2' })
    await settle()
    expect(wrapper.emitted('update:modelValue')).toHaveLength(2)
  })

  it('never shows undefined for a ref without a code', async () => {
    vi.mocked(organizationApi.tree).mockRejectedValue(
      new AxiosError('too large', 'ERR_BAD_REQUEST', undefined, undefined, { status: 400, data: { code: 'TREE_TOO_LARGE' } } as AxiosResponse),
    )
    const wrapper = mountSelect({ levels: ['SITE'], modelValue: { type: 'SITE' } })
    await settle()
    const vm = wrapper.vm as unknown as { selectedKey: string; selectOptions: { label: string }[] }
    expect(vm.selectedKey).toBe('')
    expect(vm.selectOptions.some((o) => o.label.includes('undefined'))).toBe(false)
  })

  it('treeFetchedOncePerPage', async () => {
    mountSelect({ levels: ['SITE'] })
    mountSelect({ levels: ['ASSET'], site: 's1' })
    await settle()
    expect(organizationApi.tree).toHaveBeenCalledTimes(1)

    invalidateOrgTree()
    mountSelect({ levels: ['SITE'] })
    await settle()
    expect(organizationApi.tree).toHaveBeenCalledTimes(2)
  })

  it('labels the tenant option and placeholder in the current language', async () => {
    const wrapper = mountSelect({ levels: ['PROJECT', 'SITE'], allowTenant: true })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    expect(find(vm.treeData, 'TENANT')!.label).toBe('全租户')
    expect(wrapper.findComponent(ElTreeSelect).props('placeholder')).toBe('选择组织范围')
    setLocale('en', { persist: false })
    await settle()
    expect(find(vm.treeData, 'TENANT')!.label).toBe('Entire tenant')
    expect(wrapper.findComponent(ElTreeSelect).props('placeholder')).toBe('Select an organization scope')
  })

  it('searches the tenant option case-insensitively in English', async () => {
    setLocale('en', { persist: false })
    vi.mocked(organizationApi.tree).mockRejectedValue(new AxiosError('x', 'ERR_BAD_REQUEST', undefined, undefined, { status: 400, data: { code: 'TREE_TOO_LARGE' }, statusText: '', headers: {}, config: {} as never } as never))
    vi.mocked(projectApi.list).mockResolvedValue([{ code: 'p1', name: 'North', customerCode: null, status: 'ACTIVE', createdAt: '' } as never])
    const wrapper = mountSelect({ levels: ['PROJECT'], allowTenant: true })
    await settle()
    const vm = wrapper.vm as unknown as Vm
    await vm.search('entire')
    expect(vm.searchOptions.map((o) => o.label)).toEqual(['Entire tenant'])
    await vm.search('nor')
    expect(vm.searchOptions.map((o) => o.label)).toEqual(['Project · North (p1)'])
  })
})

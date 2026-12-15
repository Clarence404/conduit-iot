/** orgScope 单元测试：组织引用转接口范围参数（全租户不带参数、资产带 includeDescendants）、键的互转与仪表盘范围请求。 */
import { describe, expect, it } from 'vitest'
import { dashboardScopeInput, orgRefKey, parseOrgRefKey, scopeParams } from './orgScope'

describe('scopeParams', () => {
  it('tenantRefGivesNoParams', () => {
    expect(scopeParams(null)).toEqual({})
    expect(scopeParams({ type: 'TENANT' })).toEqual({})
  })

  it('assetRefCarriesIncludeDescendants', () => {
    expect(scopeParams({ type: 'ASSET', code: 'a1' })).toEqual({ assetCode: 'a1', includeDescendants: true })
    expect(scopeParams({ type: 'ASSET', code: 'a1' }, false)).toEqual({ assetCode: 'a1', includeDescendants: false })
    // includeDescendants 只对资产有意义，项目与站点不带
    expect(scopeParams({ type: 'PROJECT', code: 'p1' }, false)).toEqual({ projectCode: 'p1' })
    expect(scopeParams({ type: 'SITE', code: 's1' })).toEqual({ siteCode: 's1' })
  })
})

describe('orgRefKey', () => {
  it('round-trips refs through string keys', () => {
    expect(orgRefKey({ type: 'TENANT' })).toBe('TENANT')
    expect(orgRefKey({ type: 'SITE', code: 'demo:site' })).toBe('SITE:demo:site')
    expect(parseOrgRefKey('SITE:demo:site')).toEqual({ type: 'SITE', code: 'demo:site' })
    expect(parseOrgRefKey('TENANT')).toEqual({ type: 'TENANT' })
    expect(parseOrgRefKey('')).toBeNull()
    expect(parseOrgRefKey('BOGUS:x')).toBeNull()
  })
})

describe('dashboardScopeInput', () => {
  it('maps refs to explicit dashboard scopes', () => {
    expect(dashboardScopeInput(null)).toEqual({ type: 'TENANT' })
    expect(dashboardScopeInput({ type: 'TENANT' })).toEqual({ type: 'TENANT' })
    expect(dashboardScopeInput({ type: 'PROJECT', code: 'p1' })).toEqual({ type: 'PROJECT', projectCode: 'p1' })
    expect(dashboardScopeInput({ type: 'SITE', code: 's1' })).toEqual({ type: 'SITE', siteCode: 's1' })
    expect(() => dashboardScopeInput({ type: 'ASSET', code: 'a1' })).toThrow()
  })
})

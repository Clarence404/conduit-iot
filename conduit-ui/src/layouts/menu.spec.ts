/** menuGroupsFor 单元测试：平台管理员、租户管理员（含代入）、只读用户各自的菜单分组与菜单项 */
import { describe, expect, it } from 'vitest'
import { Guide } from '@element-plus/icons-vue'
import { menuGroupsFor } from './menu'
import type { Permissions } from '@/utils/permissions'

function layout(p: Permissions) {
  return menuGroupsFor(p).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)
}

describe('menuGroupsFor', () => {
  it('gives the platform admin the overview and the tenant list', () => {
    expect(layout({ isPlatformAdmin: true, isImpersonating: false, canWrite: false, canManageUsers: false })).toEqual([
      '概览:/home',
      '开放集成:/platform-api-keys,/access',
      '系统管理:/tenants,/telemetry-replay,/rules-runtime',
    ])
    expect(menuGroupsFor({ isPlatformAdmin: true, isImpersonating: false, canWrite: false, canManageUsers: false })[2].items[0].label).toBe('租户管理')
  })

  it('gives tenant admins devices and users', () => {
    expect(layout({ isPlatformAdmin: false, isImpersonating: true, canWrite: true, canManageUsers: true })).toEqual([
      '概览:/home',
      '组织管理:/organization',
      '设备管理:/products,/devices',
      '开放集成:/access',
      '系统管理:/users',
    ])
  })

  it('adds the batch job menu under 设备管理 only when batch.read is held', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    expect(menuGroupsFor(viewer, true).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)).toContain('设备管理:/products,/devices,/batch-jobs')
    expect(layout(viewer).join('|')).not.toContain('/batch-jobs')
  })

  it('gives viewers the overview, devices and their API keys under 开放集成 (V0.7-A)', () => {
    expect(layout({ isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false })).toEqual([
      '概览:/home',
      '组织管理:/organization',
      '设备管理:/products,/devices',
      '开放集成:/api-keys,/access',
    ])
  })

  it('gives non-impersonating tenant admins 用户 under 系统管理 and API 密钥 under 开放集成 (V0.7-A)', () => {
    const groups = menuGroupsFor({ isPlatformAdmin: false, isImpersonating: false, canWrite: true, canManageUsers: true })
    expect(groups.find((g) => g.key === 'system')?.items.map((i) => i.label)).toEqual(['用户'])
    expect(groups.find((g) => g.key === 'integration')?.items.map((i) => i.label)).toEqual(['API 密钥', '接入中心'])
  })

  it('leaves API 密钥 out while impersonating (V0.7-A)', () => {
    const groups = menuGroupsFor({ isPlatformAdmin: false, isImpersonating: true, canWrite: true, canManageUsers: true })
    expect(groups.flatMap((g) => g.items.map((i) => i.path))).not.toContain('/api-keys')
  })

  it('puts 接入中心 last under 开放集成 for every identity (V0.7-A 接入中心)', () => {
    const identities = [
      { isPlatformAdmin: true, isImpersonating: false, canWrite: false, canManageUsers: false },
      { isPlatformAdmin: false, isImpersonating: false, canWrite: true, canManageUsers: true },
      { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false },
      { isPlatformAdmin: false, isImpersonating: true, canWrite: true, canManageUsers: true },
    ]
    for (const p of identities) {
      const integration = menuGroupsFor(p).find((g) => g.key === 'integration')
      const last = integration?.items.at(-1)
      expect(last?.path).toBe('/access')
      expect(last?.label).toBe('接入中心')
      expect(last?.icon).toBe(Guide)
    }
  })

  it('adds the 告警 group with the alarm center only when alarm.read is held', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    expect(menuGroupsFor(viewer, false, true).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)).toContain('告警:/alarms,/alarm-rules')
    expect(layout(viewer).join('|')).not.toContain('/alarms')
  })

  it('puts 规则管理 next to the alarm center', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    expect(menuGroupsFor(viewer, false, true).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)).toContain('告警:/alarms,/alarm-rules')
  })

  it('puts 资产 before 组织 under 组织管理 only when asset.read is held (V0.6-A)', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    expect(menuGroupsFor(viewer, false, false, true).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)).toContain(
      '组织管理:/assets,/organization',
    )
    expect(layout(viewer).join('|')).not.toContain('/assets')
  })

  it('puts 仪表盘 after 首页 under 概览 only when dashboard.read is held (V0.6-A)', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    expect(menuGroupsFor(viewer, false, false, false, true).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)[0]).toBe(
      '概览:/home,/dashboards',
    )
    expect(layout(viewer).join('|')).not.toContain('/dashboards')
  })
  it('puts 报表 right after 仪表盘 under 概览 only when report.read is held (V0.6-C)', () => {
    const viewer = { isPlatformAdmin: false, isImpersonating: false, canWrite: false, canManageUsers: false }
    const first = (...args: boolean[]) => menuGroupsFor(viewer, ...args).map((g) => `${g.title}:${g.items.map((i) => i.path).join(',')}`)[0]
    expect(first(false, false, false, true, true)).toBe('概览:/home,/dashboards,/reports')
    expect(first(false, false, false, false, true)).toBe('概览:/home,/reports')
    expect(first(false, false, false, true, false)).toBe('概览:/home,/dashboards')
  })
})

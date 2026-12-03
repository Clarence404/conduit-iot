/** batchJob 纯函数与批量任务权限判断的单元测试：灰度换算、失败率、状态文案、原因与错误码中文、查看 / 管理权限。 */
import { describe, expect, it } from 'vitest'
import type { UserView } from '@/api/types'
import { counts } from '@/views/batchTestData'
import { batchErrorText, canarySizeFor, failureRate, itemReasonText, jobStateMeta, progressSegments } from './batchJob'
import { canManageBatch, canReadBatch } from './permissions'

function user(patch: Partial<UserView> = {}): UserView {
  return {
    username: 'u',
    displayName: null,
    role: 'TENANT_ADMIN',
    tenantCode: 'east',
    tenantName: '华东',
    mustChangePassword: false,
    impersonatedBy: null,
    ...patch,
  }
}

describe('batchJob helpers', () => {
  it('converts a canary percentage to a device count rounding up, at least 1, at most the total', () => {
    expect(canarySizeFor(128, 10)).toBe(13)
    expect(canarySizeFor(100, 5)).toBe(5)
    expect(canarySizeFor(3, 5)).toBe(1)
    expect(canarySizeFor(0, 10)).toBe(0)
    expect(canarySizeFor(10, 0)).toBe(0)
    expect(canarySizeFor(10, 500)).toBe(10)
  })

  it('computes the failure rate over finished devices only', () => {
    expect(failureRate(counts({ pending: 60, succeeded: 20, failed: 20 }))).toBe(50)
    expect(failureRate(counts({ pending: 90, running: 10 }))).toBeNull()
    expect(failureRate(counts({ pending: 0, succeeded: 1, failed: 1, unknown: 1, skipped: 97 }))).toBe(33.3)
  })

  it('splits the progress bar by share of the total', () => {
    const segs = progressSegments(counts({ pending: 0, succeeded: 50, failed: 25, unknown: 15, skipped: 10 }))
    expect(segs.map((s) => [s.key, s.percent])).toEqual([
      ['succeeded', 50],
      ['failed', 25],
      ['unknown', 15],
      ['skipped', 10],
    ])
  })

  it('labels states and reasons in Chinese, passing unknown codes through', () => {
    expect(jobStateMeta('PAUSED', 'MANUAL').label).toBe('已暂停（手动）')
    expect(jobStateMeta('RUNNING', null).label).toBe('运行中')
    expect(itemReasonText('PERMISSION_REVOKED')).toContain('权限')
    expect(itemReasonText('SOMETHING_NEW')).toBe('SOMETHING_NEW')
    expect(itemReasonText(null)).toBe('—')
  })

  it('maps known error codes and leaves others to the server message', () => {
    expect(batchErrorText('NO_TARGET_DEVICES')).toContain('没有可执行')
    expect(batchErrorText('JOB_STATE_CONFLICT')).toContain('状态已变化')
    expect(batchErrorText('NOPE')).toBeNull()
    expect(batchErrorText(null)).toBeNull()
  })
})

describe('batch permissions', () => {
  it('lets tenant admins and viewers read, and only admins manage, in the compatibility window', () => {
    expect(canReadBatch(user())).toBe(true)
    expect(canReadBatch(user({ role: 'TENANT_VIEWER' }))).toBe(true)
    expect(canManageBatch(user())).toBe(true)
    expect(canManageBatch(user({ role: 'TENANT_VIEWER' }))).toBe(false)
  })

  it('uses permission codes under enforced authorization', () => {
    const scoped = user({ authorizationEnforced: true, permissions: ['batch.read'], tenantPermissions: [] })
    expect(canReadBatch(scoped)).toBe(true)
    expect(canManageBatch(scoped)).toBe(false)
    expect(canManageBatch(user({ authorizationEnforced: true, permissions: [], tenantPermissions: ['batch.manage'] }))).toBe(true)
    expect(canReadBatch(user({ authorizationEnforced: true, permissions: [], tenantPermissions: [] }))).toBe(false)
  })

  it('denies the platform admin outside a tenant and anonymous users', () => {
    expect(canReadBatch(user({ role: 'PLATFORM_ADMIN' }))).toBe(false)
    expect(canManageBatch(null)).toBe(false)
  })
})

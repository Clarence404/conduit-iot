/** batchJob 纯函数与批量任务权限判断的单元测试：灰度换算、失败率、状态文案、原因与错误码中文、查看 / 管理权限。 */
import { describe, expect, it } from 'vitest'
import { setLocale } from '@/i18n'
import type { UserView } from '@/api/types'
import { counts } from '@/views/batchTestData'
import { batchErrorText, ITEM_STATE_OPTIONS, JOB_STATE_OPTIONS, canResume, canarySizeFor, defaultJobName, deviceTabForJob, failureRate, itemReasonText, JOB_TYPE_LABELS, jobStateMeta, pauseExplain, payloadSummary, progressSegments, refColumnLabel } from './batchJob'
import { job } from '@/views/batchTestData'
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

  it('labels the rotate-secret type and its item reasons in Chinese (V0.4-B)', () => {
    expect(JOB_TYPE_LABELS.ROTATE_SECRET).toBe('轮换密钥')
    expect(payloadSummary({ type: 'ROTATE_SECRET', payload: {} })).toBe('生成新密钥并经 MQTT 加密下发')
    expect(itemReasonText('EXPIRED', null, 'ROTATE_SECRET')).toBe('过期未完成')
    expect(itemReasonText('EXPIRED', 'NO_RECONNECT', 'ROTATE_SECRET')).toBe('过期未完成（设备未用新密钥重连）')
    expect(itemReasonText('REJECTED', '1 设备不支持在线轮换', 'ROTATE_SECRET')).toBe('设备拒绝（1 设备不支持在线轮换）')
    expect(itemReasonText('DISPATCH_FAILED')).toBe('下发失败')
    expect(itemReasonText('DEVICE_RETIRED')).toBe('设备已退役')
    expect(itemReasonText('NO_ACK', null, 'ROTATE_SECRET')).toBe('设备未确认新密钥')
    // 轮换被人工取消 / 取代：原因取轮换状态，说明不再重复显示状态码
    expect(itemReasonText('CANCELLED', 'CANCELLED', 'ROTATE_SECRET')).toBe('轮换已被取消')
    expect(itemReasonText('SUPERSEDED', 'SUPERSEDED', 'ROTATE_SECRET')).toBe('轮换已被新的轮换取代')
    expect(itemReasonText('RESET', 'CANCELLED', 'ROTATE_SECRET')).toBe('轮换因重置密钥取消')
    // 其他类型的 REJECTED 文案不变
    expect(itemReasonText('REJECTED', null, 'SET_DESIRED')).toBe('设备拒绝了期望值')
  })

  it('links each job type to its device tab and names its reference column (V0.4-B)', () => {
    expect(deviceTabForJob('ROTATE_SECRET')).toBe('credential')
    expect(deviceTabForJob('SET_DESIRED')).toBe('shadow')
    expect(deviceTabForJob('INVOKE_SERVICE')).toBe('control')
    expect(refColumnLabel('ROTATE_SECRET')).toBe('轮换 id')
  })

  it('labels the upgrade-firmware type, its reasons, pause reason and target version (V0.4-C)', () => {
    expect(JOB_TYPE_LABELS.UPGRADE_FIRMWARE).toBe('升级固件')
    expect(itemReasonText('ALREADY_AT_VERSION', null, 'UPGRADE_FIRMWARE')).toBe('已是目标版本')
    expect(itemReasonText('DEVICE_FAILED', '3 存储空间不足', 'UPGRADE_FIRMWARE')).toBe('设备报告失败（3 存储空间不足）')
    expect(itemReasonText('NO_ACK', null, 'UPGRADE_FIRMWARE')).toBe('设备未响应升级（设备未在 2 分钟内响应，之后的结果见设备固件记录）')
    expect(itemReasonText('TIMED_OUT', 'NO_RESULT', 'UPGRADE_FIRMWARE')).toBe('结果未知（有效期内没有结果）')
    expect(itemReasonText('DISPATCH_FAILED', null, 'UPGRADE_FIRMWARE')).toBe('下发失败')
    expect(itemReasonText('OTA_NOT_CONFIGURED', null, 'UPGRADE_FIRMWARE')).toBe('未配置固件下载地址')
    expect(itemReasonText('PACKAGE_DELETED', null, 'UPGRADE_FIRMWARE')).toBe('固件包已删除')
    expect(itemReasonText('SUPERSEDED', 'CANCELLED', 'UPGRADE_FIRMWARE')).toBe('升级已被新的升级取代')
    expect(itemReasonText('CANCELLED', 'CANCELLED', 'UPGRADE_FIRMWARE')).toBe('升级已被取消')
    // 轮换的 NO_ACK 文案不受影响
    expect(itemReasonText('NO_ACK', null, 'ROTATE_SECRET')).toBe('设备未确认新密钥')
    expect(jobStateMeta('PAUSED', 'PACKAGE_DELETED').label).toBe('已暂停（固件包已删除）')
    expect(pauseExplain(job({ type: 'UPGRADE_FIRMWARE', state: 'PAUSED', pauseReason: 'PACKAGE_DELETED' }))).toContain('固件包已删除')
    expect(payloadSummary({ type: 'UPGRADE_FIRMWARE', payload: { packageId: 2, timeoutMinutes: 60 }, targetVersion: '1.1.0' })).toBe('升级到 1.1.0（单台有效期 60 分钟）')
    expect(payloadSummary({ type: 'UPGRADE_FIRMWARE', payload: { packageId: 2, timeoutMinutes: 60 }, targetVersion: null })).toBe('固件包已删除')
    expect(deviceTabForJob('UPGRADE_FIRMWARE')).toBe('firmware')
    expect(refColumnLabel('UPGRADE_FIRMWARE')).toBe('升级 id')
    // 与服务端 detail 同义的码不再映射
    expect(batchErrorText('PACKAGE_NOT_FOUND')).toBeNull()
    expect(batchErrorText('OTA_NOT_CONFIGURED')).toContain('未配置固件下载地址')
    // 固件包已删除的暂停不能继续：隐藏「继续」，说明与 409 文案都写明取消后用新包重建
    expect(canResume({ state: 'PAUSED', pauseReason: 'PACKAGE_DELETED' })).toBe(false)
    expect(canResume({ state: 'PAUSED', pauseReason: 'THRESHOLD' })).toBe(true)
    expect(canResume({ state: 'RUNNING', pauseReason: null })).toBe(false)
    expect(pauseExplain(job({ type: 'UPGRADE_FIRMWARE', state: 'PAUSED', pauseReason: 'PACKAGE_DELETED' }))).toContain('取消后用新包重建')
    expect(batchErrorText('PACKAGE_DELETED')).toBeNull()
  })

  it('maps known error codes and leaves others to the server message', () => {
    expect(batchErrorText('TOO_MANY_ACTIVE_JOBS')).toContain('请先完成或取消')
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

describe('gateway reasons (V0.4-D)', () => {
  it('explains SUB_DEVICE_VIA_GATEWAY for skipped batch items', () => {
    expect(itemReasonText('SUB_DEVICE_VIA_GATEWAY', null, 'UPGRADE_FIRMWARE')).toContain('网关')
  })
})

describe('batch labels and locale', () => {
  it('labels follow locale after switch', () => {
    expect(JOB_TYPE_LABELS.SET_DESIRED).toBe('设期望值')
    setLocale('en', { persist: false })
    expect(JOB_TYPE_LABELS.SET_DESIRED).toBe('Set desired values')
    expect(JOB_STATE_OPTIONS[0].label).toBe('Running')
    expect(ITEM_STATE_OPTIONS[0].label).toBe('Pending')
    expect(itemReasonText('NO_ACK', null, 'ROTATE_SECRET')).toBe('The device did not acknowledge the new secret')
    expect(itemReasonText('REJECTED', '1 x', 'ROTATE_SECRET')).toBe('Rejected by the device (1 x)')
    expect(batchErrorText('JOB_STATE_CONFLICT')).toContain('refresh and try again')
  })

  it('uses the singular in English for one device', () => {
    setLocale('en', { persist: false })
    expect(defaultJobName('ROTATE_SECRET', 'x', 'All devices', 1)).toBe('Rotate secrets: x (All devices, 1 device)')
    expect(defaultJobName('ROTATE_SECRET', 'x', 'All devices', 2)).toBe('Rotate secrets: x (All devices, 2 devices)')
  })
})

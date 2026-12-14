/**
 * ota 纯函数的单元测试（V0.4-C spec 7）：字节数格式化的边界、升级状态与步骤的中文、记录状态标签、结束原因、
 * 版本号与校验值的前端规则、SHA-256 缩写、接口错误码中文。
 */
import { describe, expect, it } from 'vitest'
import {
  formatBytes,
  isUpgradeActive,
  otaErrorText,
  shortSha,
  upgradeReasonText,
  upgradeStateLabel,
  upgradeStateMeta,
  validSha256,
  validVersion,
} from './ota'

describe('formatBytes', () => {
  it('uses B below 1 KiB', () => {
    expect(formatBytes(0)).toBe('0 B')
    expect(formatBytes(1)).toBe('1 B')
    expect(formatBytes(1023)).toBe('1023 B')
  })

  it('uses KiB with one decimal from 1 KiB', () => {
    expect(formatBytes(1024)).toBe('1.0 KiB')
    expect(formatBytes(1536)).toBe('1.5 KiB')
    expect(formatBytes(262144)).toBe('256.0 KiB')
  })

  it('switches to MiB instead of showing 1024.0 KiB', () => {
    expect(formatBytes(1048575)).toBe('1.0 MiB')
    expect(formatBytes(1048576)).toBe('1.0 MiB')
    expect(formatBytes(64 * 1024 * 1024)).toBe('64.0 MiB')
    expect(formatBytes(1572864)).toBe('1.5 MiB')
  })

  it('shows — for missing or invalid sizes', () => {
    expect(formatBytes(Number.NaN)).toBe('—')
    expect(formatBytes(-1)).toBe('—')
  })
})

describe('upgradeStateLabel', () => {
  it('describes the upgrade in progress by step', () => {
    expect(upgradeStateLabel('NOTIFIED', null)).toBe('等待设备响应')
    expect(upgradeStateLabel('IN_PROGRESS', 'DOWNLOADING')).toBe('下载中')
    expect(upgradeStateLabel('IN_PROGRESS', 'VERIFYING')).toBe('校验中')
    expect(upgradeStateLabel('IN_PROGRESS', 'INSTALLING')).toBe('安装中')
    expect(upgradeStateLabel('IN_PROGRESS', null)).toBe('升级中')
  })

  it('describes the final states', () => {
    expect(upgradeStateLabel('SUCCEEDED', 'INSTALLING')).toBe('成功')
    expect(upgradeStateLabel('FAILED', 'FAILED')).toBe('失败')
    expect(upgradeStateLabel('TIMED_OUT', null)).toBe('结果未知')
    expect(upgradeStateLabel('CANCELLED', null)).toBe('已取消')
    expect(upgradeStateLabel('SOMETHING', null)).toBe('SOMETHING')
  })
})

describe('upgradeStateMeta', () => {
  it('labels the six record states in Chinese with tag colors', () => {
    expect(upgradeStateMeta('NOTIFIED')).toEqual({ label: '已通知', tagType: 'primary' })
    expect(upgradeStateMeta('IN_PROGRESS')).toEqual({ label: '升级中', tagType: 'primary' })
    expect(upgradeStateMeta('SUCCEEDED')).toEqual({ label: '成功', tagType: 'success' })
    expect(upgradeStateMeta('FAILED')).toEqual({ label: '失败', tagType: 'danger' })
    expect(upgradeStateMeta('TIMED_OUT')).toEqual({ label: '结果未知', tagType: 'warning' })
    expect(upgradeStateMeta('CANCELLED')).toEqual({ label: '已取消', tagType: 'info' })
    expect(upgradeStateMeta('X').label).toBe('X')
  })

  it('treats only NOTIFIED and IN_PROGRESS as active', () => {
    expect(isUpgradeActive('NOTIFIED')).toBe(true)
    expect(isUpgradeActive('IN_PROGRESS')).toBe(true)
    expect(isUpgradeActive('TIMED_OUT')).toBe(false)
    expect(isUpgradeActive('SUCCEEDED')).toBe(false)
  })
})

describe('upgradeReasonText', () => {
  it('translates end reasons', () => {
    expect(upgradeReasonText(null)).toBe('—')
    expect(upgradeReasonText('SUPERSEDED')).toBe('已被新的升级取代')
    expect(upgradeReasonText('RETIRED')).toBe('设备已退役')
    expect(upgradeReasonText('DISABLED')).toBe('设备已停用')
    expect(upgradeReasonText('DISPATCH_FAILED')).toBe('下发失败')
    expect(upgradeReasonText('NO_ACK')).toBe('设备未响应升级')
    expect(upgradeReasonText('NO_RESULT')).toBe('有效期内没有结果')
    expect(upgradeReasonText('NEW_CODE')).toBe('NEW_CODE')
  })

  it('notes a timed-out upgrade later confirmed by the device', () => {
    expect(upgradeReasonText('NO_RESULT', true)).toBe('有效期内没有结果（之后设备上报了目标版本）')
  })
})

describe('validation and display helpers', () => {
  it('validates versions with the platform rule', () => {
    expect(validVersion('1.1.0')).toBe(true)
    expect(validVersion('v2.0.0-rc.1+build')).toBe(true)
    expect(validVersion('A'.repeat(32))).toBe(true)
    expect(validVersion('A'.repeat(33))).toBe(false)
    expect(validVersion('.1')).toBe(false)
    expect(validVersion('1 0')).toBe(false)
    expect(validVersion('')).toBe(false)
  })

  it('validates an optional SHA-256 as 64 hex characters in any case', () => {
    expect(validSha256('a'.repeat(64))).toBe(true)
    expect(validSha256('AbCdEf'.repeat(10) + 'abcd')).toBe(true)
    expect(validSha256('a'.repeat(63))).toBe(false)
    expect(validSha256('g'.repeat(64))).toBe(false)
  })

  it('shortens the SHA-256 to 12 characters', () => {
    expect(shortSha('0123456789abcdef'.repeat(4))).toBe('0123456789ab')
  })

  it('translates OTA error codes, returning null for unmapped codes', () => {
    expect(otaErrorText('CHECKSUM_MISMATCH')).toContain('SHA-256 与填写的校验值不一致')
    expect(otaErrorText('PACKAGE_VERSION_EXISTS')).toContain('已有同版本的固件包')
    expect(otaErrorText('PACKAGE_IN_USE')).toContain('进行中的升级')
    expect(otaErrorText('ALREADY_AT_VERSION')).toContain('已是此版本')
    expect(otaErrorText('OTA_NOT_CONFIGURED')).toContain('未配置固件下载地址')
    expect(otaErrorText('OTA_DISPATCH_FAILED')).toContain('请重新发起')
    expect(otaErrorText('FILE_TOO_LARGE')).toContain('64 MiB')
    expect(otaErrorText('UNMAPPED')).toBeNull()
    expect(otaErrorText(null)).toBeNull()
  })
})

describe('sub-device errors (V0.4-D)', () => {
  it('explains that sub-devices behind a gateway cannot be upgraded', () => {
    expect(otaErrorText('SUB_DEVICE_VIA_GATEWAY')).toContain('网关')
  })
})

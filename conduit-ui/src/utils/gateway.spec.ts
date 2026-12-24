/** gateway 工具测试（V0.4-D）：子设备容量、在线来源解析、节点类型与接入方式、错误码中文 */
import { describe, expect, it } from 'vitest'
import { setLocale } from '@/i18n'
import { accessKind, gatewayErrorText, gatewayHidden, hiddenGatewayText, isOnlineViaGateway, MAX_SUB_DEVICES, nodeTypeLabel, onlineViaGateway, remainingCapacity } from './gateway'

describe('gateway helpers', () => {
  it('computes the remaining capacity and never goes negative', () => {
    expect(MAX_SUB_DEVICES).toBe(200)
    expect(remainingCapacity(0)).toBe(200)
    expect(remainingCapacity(199)).toBe(1)
    expect(remainingCapacity(250)).toBe(0)
  })

  it('extracts the gateway key from the online source only for gateway:…', () => {
    expect(onlineViaGateway('gateway:gw1')).toBe('gw1')
    expect(onlineViaGateway('direct')).toBeNull()
    expect(onlineViaGateway('gateway:')).toBeNull()
    expect(onlineViaGateway(null)).toBeNull()
    expect(onlineViaGateway(undefined)).toBeNull()
  })

  it('treats a bare "gateway" (gateway out of scope, no key) as online via gateway without a key', () => {
    expect(isOnlineViaGateway('gateway')).toBe(true)
    expect(isOnlineViaGateway('gateway:gw1')).toBe(true)
    expect(isOnlineViaGateway('direct')).toBe(false)
    expect(isOnlineViaGateway(null)).toBe(false)
    expect(isOnlineViaGateway(undefined)).toBe(false)
    expect(onlineViaGateway('gateway')).toBeNull()
  })

  it('labels node types and access kinds', () => {
    expect(nodeTypeLabel('GATEWAY')).toBe('网关')
    expect(nodeTypeLabel('DIRECT')).toBe('直连设备')
    expect(nodeTypeLabel(undefined)).toBe('直连设备')
    expect(accessKind({ gatewayKey: 'gw1' }, false)).toBe('sub')
    expect(accessKind({ gatewayKey: null }, true)).toBe('gateway')
    expect(accessKind({}, false)).toBe('direct')
    // 网关不在调用者范围内：gatewayKey 为空但 hasGateway 为 true，仍是经网关
    expect(accessKind({ gatewayKey: null, hasGateway: true }, false)).toBe('sub')
    expect(accessKind({ gatewayKey: null, hasGateway: false }, false)).toBe('direct')
  })

  it('tells a hidden gateway apart from a direct device', () => {
    expect(gatewayHidden({ gatewayKey: null, hasGateway: true })).toBe(true)
    expect(gatewayHidden({ gatewayKey: 'gw1', hasGateway: true })).toBe(false)
    expect(gatewayHidden({ gatewayKey: null, hasGateway: false })).toBe(false)
    expect(gatewayHidden({})).toBe(false)
    expect(hiddenGatewayText()).toBe('经网关（无权查看）')
  })

  it('adds a context-only explanation for some codes and leaves the rest to the server detail', () => {
    expect(gatewayErrorText('NOT_A_GATEWAY')).toBe('该设备所属产品不是网关产品，不能绑定子设备')
    for (const code of ['GATEWAY_CANNOT_BE_CHILD', 'ALREADY_BOUND', 'TOO_MANY_SUB_DEVICES', 'NODE_TYPE_LOCKED', 'X']) {
      expect(gatewayErrorText(code)).toBeNull()
    }
    expect(gatewayErrorText(null)).toBeNull()
  })

  it('labels follow the locale after switching', () => {
    setLocale('en', { persist: false })
    expect(hiddenGatewayText()).toBe('Via gateway (no access)')
    expect(gatewayErrorText('NOT_A_GATEWAY')).toContain('not a gateway product')
  })
})

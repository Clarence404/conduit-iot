/** gateway 工具测试（V0.4-D）：子设备容量、在线来源解析、节点类型与接入方式、错误码中文 */
import { describe, expect, it } from 'vitest'
import { accessKind, gatewayErrorText, MAX_SUB_DEVICES, nodeTypeLabel, onlineViaGateway, remainingCapacity } from './gateway'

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

  it('labels node types and access kinds', () => {
    expect(nodeTypeLabel('GATEWAY')).toBe('网关')
    expect(nodeTypeLabel('DIRECT')).toBe('直连设备')
    expect(nodeTypeLabel(undefined)).toBe('直连设备')
    expect(accessKind({ gatewayKey: 'gw1' }, false)).toBe('sub')
    expect(accessKind({ gatewayKey: null }, true)).toBe('gateway')
    expect(accessKind({}, false)).toBe('direct')
  })

  it('maps error codes to Chinese and returns null otherwise', () => {
    for (const code of ['NOT_A_GATEWAY', 'GATEWAY_CANNOT_BE_CHILD', 'ALREADY_BOUND', 'TOO_MANY_SUB_DEVICES', 'NODE_TYPE_LOCKED']) {
      expect(gatewayErrorText(code)).toMatch(/[一-龥]/)
    }
    expect(gatewayErrorText('X')).toBeNull()
    expect(gatewayErrorText(null)).toBeNull()
  })
})

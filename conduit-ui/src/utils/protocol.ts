/**
 * 接入协议的显示规则（V1.1-D，纯函数）：产品上选「打算用什么」，设备上显示「实际用什么」。两者不同只提示，不影响收数据。
 */
import type { AccessProtocol, DeviceView } from '@/api/types'
import { t } from '@/i18n'

/** 设备自己连平台的协议 */
export const DIRECT_PROTOCOLS: AccessProtocol[] = ['MQTT', 'HTTP', 'COAP']
/** 由现场采集程序读取的协议 */
export const COLLECTED_PROTOCOLS: AccessProtocol[] = ['MODBUS', 'OPCUA']

/** 协议名称 */
export function protocolLabel(p: AccessProtocol | null | undefined): string {
  return t(`product.enums.protocol.${p ?? 'MQTT'}`)
}

/** 是否经现场采集程序：产品有采集点表，设备没有连接参数 */
export function isCollected(p: AccessProtocol | null | undefined): boolean {
  return p != null && COLLECTED_PROTOCOLS.includes(p)
}

/** 是否不保持连接：离线按「多久没上报」判断 */
export function isConnectionless(p: AccessProtocol | null | undefined): boolean {
  return p === 'HTTP' || p === 'COAP'
}

type Access = Pick<DeviceView, 'protocol' | 'productProtocol'>

/** 设备显示的协议：最近一次实际用的，从没连过的显示产品上选的 */
export function deviceProtocol(d: Access): AccessProtocol {
  return d.protocol ?? d.productProtocol ?? 'MQTT'
}

/** 实际用的与产品上选的不同 */
export function protocolDiffers(d: Access): boolean {
  return d.protocol != null && d.productProtocol != null && d.protocol !== d.productProtocol
}

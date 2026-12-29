/**
 * 网关与子设备的显示规则（纯函数，V0.4-D spec 9）：每台网关的子设备上限、剩余容量、在线来源、接入方式与接口错误码的补充说明（按当前语言）。
 * 界面只用这里的结果，不在组件里散落文案。
 */
import type { DeviceView, NodeType } from '@/api/types'
import { t } from '@/i18n'

/** 每台网关最多绑定的子设备数（与服务端 TOO_MANY_SUB_DEVICES 一致） */
export const MAX_SUB_DEVICES = 200

/** 网关还能再绑几台（已绑定数超过上限时为 0） */
export function remainingCapacity(current: number): number {
  return Math.max(MAX_SUB_DEVICES - current, 0)
}

const VIA_PREFIX = 'gateway:'

/** 经网关在线时返回网关的 deviceKey；直连、离线或没有记录返回 null */
export function onlineViaGateway(onlineVia: string | null | undefined): string | null {
  return onlineVia && onlineVia.startsWith(VIA_PREFIX) && onlineVia.length > VIA_PREFIX.length ? onlineVia.slice(VIA_PREFIX.length) : null
}

/**
 * 是否经网关在线：onlineVia 为 gateway:{Key}（网关可见），或不带 Key 的 gateway（网关不在调用者授权范围内，服务端不透露 Key）。
 */
export function isOnlineViaGateway(onlineVia: string | null | undefined): boolean {
  return onlineVia === 'gateway' || onlineViaGateway(onlineVia) !== null
}

/** 是否用 HTTP 上报在线（V1.1-A）：没有连接，平台不能向它下发 */
export function isOnlineViaHttp(onlineVia: string | null | undefined): boolean {
  return onlineVia === 'http'
}

/** 产品节点类型的名称（按当前语言） */
export function nodeTypeLabel(nodeType: NodeType | string | null | undefined): string {
  return t(nodeType === 'GATEWAY' ? 'product.enums.nodeType.GATEWAY' : 'product.enums.nodeType.DIRECT')
}

/** 设备接入方式：已绑定网关为 sub（经网关）；网关产品的设备为 gateway；其余为 direct */
export type AccessKind = 'direct' | 'sub' | 'gateway'

/**
 * 判断设备的接入方式。
 * @param device 设备视图（gatewayKey 非空或 hasGateway 为 true 即经网关；后者在网关不在调用者范围内时 gatewayKey 为空）
 * @param isGatewayProduct 设备所属产品是否为网关产品（调用方由产品列表得出，未知时传 false）
 */
export function accessKind(device: Pick<DeviceView, 'gatewayKey' | 'hasGateway'>, isGatewayProduct: boolean): AccessKind {
  if (device.gatewayKey || device.hasGateway) return 'sub'
  return isGatewayProduct ? 'gateway' : 'direct'
}

/** 经网关但网关不在调用者授权范围内（只知道有网关，不知道是哪台）时的说明（按当前语言） */
export function hiddenGatewayText(): string {
  return t('device.hiddenGateway')
}

/** 是否为「经网关但网关不在调用者范围内」：hasGateway 为 true 而 gatewayKey 为空 */
export function gatewayHidden(device: Pick<DeviceView, 'gatewayKey' | 'hasGateway'>): boolean {
  return !device.gatewayKey && device.hasGateway === true
}

/**
 * 需要界面额外说明的网关错误码；其他错误码直接显示服务端已本地化的 detail（它带上了具体的设备 Key 与上限）。
 */
const ERROR_EXTRAS = ['NOT_A_GATEWAY']

/** 带额外说明的网关错误文字；其他错误码返回 null（调用方退回服务端的 detail） */
export function gatewayErrorText(code: string | null): string | null {
  return code && ERROR_EXTRAS.includes(code) ? t(`device.gatewayError.${code}`) : null
}

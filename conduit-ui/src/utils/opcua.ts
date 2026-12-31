/**
 * OPC UA 采集的显示与 CSV 规则（纯函数，V1.1-C）：失败原因的说明、证书指纹的分组显示、点表的导入导出、浏览选点时的对应。
 */
import type { BrowseNode, NodeSpec, OpcUaSecurity, ServerSpec } from '@/api/collector'
import type { PropertyView } from '@/api/types'
import { lazyLabels } from '@/i18n/lazyLabels'
import { toCsv } from './csv'
import { number, records } from './modbus'

/** 节点里的占位符，读取时换成设备自己的标识 */
export const PLACEHOLDER = '{id}'
export const SECURITIES: readonly OpcUaSecurity[] = ['SIGN_AND_ENCRYPT', 'SIGN', 'NONE']
export const SECURITY_LABELS: Record<OpcUaSecurity, string> = lazyLabels(SECURITIES, 'collector.opcua.security')
/** 列表里用的，不带「推荐」 */
export const SECURITY_SHORT: Record<OpcUaSecurity, string> = lazyLabels(SECURITIES, 'collector.opcua.securityShort')
export const DEFAULT_SERVER: ServerSpec = { name: '', url: 'opc.tcp://', security: 'SIGN_AND_ENCRYPT', account: null, fingerprint: null }

const ERRORS = [
  'CONNECT_FAILED', 'TIMEOUT', 'DEVICE_ERROR', 'BAD_REPLY', 'NOT_TRUSTED_BY_SERVER', 'SERVER_CERT_UNTRUSTED', 'SERVER_CERT_CHANGED',
  'SECURITY_UNSUPPORTED', 'LOGIN_UNSUPPORTED', 'LOGIN_FAILED', 'ACCOUNT_MISSING', 'NODE_NOT_FOUND', 'ACCESS_DENIED', 'BAD_QUALITY',
  'TYPE_MISMATCH',
] as const
const ERROR_SHORT: Record<string, string> = lazyLabels(ERRORS, 'collector.opcua.error')
const ERROR_HINT: Record<string, string> = lazyLabels(ERRORS, 'collector.opcua.hint')

/** 失败的简短原因 */
export function opcuaError(code: string): string {
  return ERROR_SHORT[code] ?? code
}

/** 失败时该检查什么 */
export function opcuaHint(code: string): string {
  return ERROR_HINT[code] ?? code
}

/** 指纹每 4 位一组，方便与服务器上显示的核对 */
export function groupFingerprint(fingerprint: string): string {
  return (fingerprint.match(/.{1,4}/g) ?? []).join(' ').toUpperCase()
}

/** 能采集的测点：计算字段由平台算，不采集；文本可以 */
export function opcuaCollectable(p: PropertyView): boolean {
  return !p.expression
}

/** 倍率与偏移只对数值有意义 */
export function scalable(p: PropertyView | undefined): boolean {
  return p?.dataType !== 'BOOL' && p?.dataType !== 'TEXT'
}

/** 去掉空白与没有意义的字段，再提交 */
export function normalizeNode(p: NodeSpec): NodeSpec {
  return { property: p.property, node: p.node.trim(), scale: p.scale ?? null, offset: p.offset ?? null }
}

const COLUMNS = ['property', 'node', 'scale', 'offset'] as const

/** 导出点表 */
export function nodesCsv(points: NodeSpec[]): string {
  return toCsv([[...COLUMNS], ...points.map((p) => COLUMNS.map((c) => p[c]))])
}

/** 读取点表 CSV；内容是否合理由服务端检查 */
export function parseNodesCsv(text: string): NodeSpec[] {
  return records(text, ['property', 'node']).map((r, i) => ({
    property: r.property!,
    node: r.node!,
    scale: number(r.scale ?? '', i, 'scale', true),
    offset: number(r.offset ?? '', i, 'offset', true),
  }))
}

/** 把节点里的设备名换成占位符；没填设备名时原样返回 */
export function withPlaceholder(node: string, deviceName: string): string {
  return deviceName ? node.split(deviceName).join(PLACEHOLDER) : node
}

/** 变量名与测点的标识或名称相同（不分大小写）时自动对应；已经被用掉的不给 */
export function matchProperty(variable: BrowseNode, properties: PropertyView[], used: ReadonlySet<string>): string | null {
  const name = variable.name.trim().toLowerCase()
  return (
    properties.find((p) => !used.has(p.identifier) && (p.identifier.toLowerCase() === name || p.name.trim().toLowerCase() === name))
      ?.identifier ?? null
  )
}

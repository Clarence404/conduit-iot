/**
 * 现场采集：Modbus（V1.1-B）与 OPC UA（V1.1-C）的点表、网关的采集情况、子设备设置，以及试读、试连与浏览。
 */
import { http } from './client'

/** 寄存器区 */
export type ModbusArea = 'COIL' | 'DISCRETE_INPUT' | 'HOLDING_REGISTER' | 'INPUT_REGISTER'
/** 寄存器里的数据类型 */
export type ModbusType = 'INT16' | 'UINT16' | 'BIT' | 'INT32' | 'UINT32' | 'FLOAT32' | 'INT64' | 'UINT64' | 'FLOAT64'
export type ByteOrder = 'ABCD' | 'CDAB' | 'BADC' | 'DCBA'
export type Framing = 'TCP' | 'RTU_OVER_TCP'

/** 点表的一行；address 从 0 开始 */
export interface PointSpec {
  property: string
  area: ModbusArea
  address: number
  dataType?: ModbusType | null
  byteOrder?: ByteOrder | null
  bit?: number | null
  scale?: number | null
  offset?: number | null
}

/** 一台设备的采集地址 */
export interface AddressSpec {
  host: string
  port: number
  framing: Framing
  unitId: number
  intervalSeconds: number
}

/** OPC UA 点表的一行；node 里的 {id} 读取时换成设备自己的标识 */
export interface NodeSpec {
  property: string
  node: string
  scale?: number | null
  offset?: number | null
}

export type OpcUaSecurity = 'NONE' | 'SIGN' | 'SIGN_AND_ENCRYPT'

/** 一个 OPC UA 连接；account 是现场配置文件里的账号名称，fingerprint 是信任的服务器证书 */
export interface ServerSpec {
  name: string
  url: string
  security: OpcUaSecurity
  account: string | null
  fingerprint: string | null
}

/** 证书的说明，时间为毫秒 */
export interface CertificateInfo {
  subject: string
  notBefore: number
  notAfter: number
  fingerprint: string
}

/** 连接与运行情况；connected 为 null 表示没有设备在用或还没有报告 */
export interface ServerView extends ServerSpec {
  id: number
  deviceCount: number
  connected: boolean | null
  error: string | null
  detail: string | null
  serverCertificate: CertificateInfo | null
}

/** 一台设备用哪个连接 */
export interface OpcUaAddressSpec {
  serverId: number
  nodeKey: string | null
  intervalSeconds: number
}

/** 浏览到的节点 */
export interface BrowseNode {
  node: string
  name: string
  variable: boolean
  children: boolean
  type?: string
  raw?: string
  quality?: string
}

/** OPC UA 试读的一个测点 */
export interface OpcUaReadPoint {
  property: string
  node: string
  type?: string
  raw?: string
  value?: number | boolean | string
  quality?: string
  sourceTime?: number
  error?: string
}

/** 试连、浏览或试读的结果 */
export interface OpcUaResult {
  done: boolean
  error: string | null
  detail: string | null
  serverName: string | null
  serverCertificate: CertificateInfo | null
  collectorCertificate: CertificateInfo | null
  nodes: BrowseNode[]
  more: boolean
  points: OpcUaReadPoint[]
}

/** 可以用来浏览选点的连接 */
export interface ServerOption {
  id: number
  name: string
  gatewayKey: string
  gatewayName: string
}

/** 一台子设备的采集情况 */
export interface CollectedDevice {
  deviceKey: string
  name: string
  productKey: string
  productName: string
  status: string
  address: AddressSpec | null
  /** OPC UA 的设置，与 address 至多一个有值 */
  opcua: OpcUaAddressSpec | null
  /** 所属产品的采集方式，还没有点表为 null */
  method: 'MODBUS' | 'OPCUA' | null
  /** 所属产品点表的行数，0 时不采集 */
  pointCount: number
  lastAt: number | null
  lastOkAt: number | null
  /** 最近一次失败的原因码，成功为 null */
  error: string | null
  badPoints: string[]
  /** 读不了的测点 → 原因码，旧采集程序不报 */
  pointErrors: Record<string, string>
}

/** 网关的采集情况 */
export interface CollectorView {
  version: string
  reportedVersion: string | null
  reportedAt: number | null
  pendingBytes: number | null
  droppedBytes: number | null
  tooLarge: boolean
  /** 采集程序支持的采集方式，旧程序不报为空 */
  features: string[]
  opcuaServers: ServerView[]
  devices: CollectedDevice[]
}

/** 试读的一个测点：hex 原始字节、raw 原始值、value 换算后的值，或 error 原因码 */
export interface TestReadPoint {
  property: string
  hex?: string
  raw?: number
  value?: number | boolean
  error?: string
}

const productBase = (productKey: string) => `/api/v1/products/${encodeURIComponent(productKey)}`
const product = (productKey: string) => `${productBase(productKey)}/modbus-points`
const gateway = (gatewayKey: string) => `/api/v1/devices/${encodeURIComponent(gatewayKey)}/collector`

export const collectorApi = {
  points: (productKey: string) => http.get<{ points: PointSpec[] }>(product(productKey)).then((r) => r.data.points),
  /** 整份替换点表 */
  savePoints: (productKey: string, points: PointSpec[]) =>
    http.put<{ points: PointSpec[] }>(product(productKey), { points }).then((r) => r.data.points),
  view: (gatewayKey: string) => http.get<CollectorView>(gateway(gatewayKey)).then((r) => r.data),
  /** 设置一批子设备的地址，address 为 null 即不再采集；返回最新情况 */
  saveAddresses: (gatewayKey: string, devices: { deviceKey: string; address: AddressSpec | null }[]) =>
    http.put<CollectorView>(`${gateway(gatewayKey)}/addresses`, { devices }).then((r) => r.data),
  /** 发起试读，返回 id；不给 address 时用已保存的 */
  startTestRead: (gatewayKey: string, deviceKey: string, address?: AddressSpec) =>
    http.post<{ id: string }>(`${gateway(gatewayKey)}/test-reads`, { deviceKey, address }).then((r) => r.data.id),
  testRead: (gatewayKey: string, id: string) =>
    http
      .get<{ done: boolean; points: TestReadPoint[] }>(`${gateway(gatewayKey)}/test-reads/${encodeURIComponent(id)}`)
      .then((r) => r.data),
}

const started = (url: string, body: unknown) => http.post<{ id: string }>(url, body).then((r) => r.data.id)

/** OPC UA 的接口；试连、浏览、试读先返回编号，再用 result 取结果 */
export const opcuaApi = {
  points: (productKey: string) => http.get<{ points: NodeSpec[] }>(`${productBase(productKey)}/opcua-points`).then((r) => r.data.points),
  savePoints: (productKey: string, points: NodeSpec[]) =>
    http.put<{ points: NodeSpec[] }>(`${productBase(productKey)}/opcua-points`, { points }).then((r) => r.data.points),
  serverOptions: (productKey: string) => http.get<ServerOption[]>(`${productBase(productKey)}/opcua-servers`).then((r) => r.data),
  /** 新建或修改连接，返回最新情况 */
  saveServer: (gatewayKey: string, spec: ServerSpec, id?: number) =>
    (id === undefined
      ? http.post<CollectorView>(`${gateway(gatewayKey)}/opcua-servers`, spec)
      : http.put<CollectorView>(`${gateway(gatewayKey)}/opcua-servers/${id}`, spec)
    ).then((r) => r.data),
  deleteServer: (gatewayKey: string, id: number) => http.delete(`${gateway(gatewayKey)}/opcua-servers/${id}`),
  saveAddresses: (gatewayKey: string, devices: { deviceKey: string; address: OpcUaAddressSpec | null }[]) =>
    http.put<CollectorView>(`${gateway(gatewayKey)}/opcua-addresses`, { devices }).then((r) => r.data),
  startTest: (gatewayKey: string, spec: ServerSpec) => started(`${gateway(gatewayKey)}/opcua-tests`, spec),
  startBrowse: (gatewayKey: string, serverId: number, node?: string, offset = 0) =>
    started(`${gateway(gatewayKey)}/opcua-browses`, { serverId, node, offset }),
  startRead: (gatewayKey: string, deviceKey: string, address?: OpcUaAddressSpec) =>
    started(`${gateway(gatewayKey)}/opcua-reads`, { deviceKey, address }),
  result: (gatewayKey: string, id: string) =>
    http.get<OpcUaResult>(`${gateway(gatewayKey)}/opcua-results/${encodeURIComponent(id)}`).then((r) => r.data),
}

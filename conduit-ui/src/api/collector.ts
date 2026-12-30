/**
 * Modbus 采集（V1.1-B）：产品的点表、网关的采集情况、子设备地址与试读。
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

/** 一台子设备的采集情况 */
export interface CollectedDevice {
  deviceKey: string
  name: string
  productKey: string
  productName: string
  status: string
  address: AddressSpec | null
  /** 所属产品点表的行数，0 时不采集 */
  pointCount: number
  lastAt: number | null
  lastOkAt: number | null
  /** 最近一次失败的原因码，成功为 null */
  error: string | null
  badPoints: string[]
}

/** 网关的采集情况 */
export interface CollectorView {
  version: string
  reportedVersion: string | null
  reportedAt: number | null
  pendingBytes: number | null
  droppedBytes: number | null
  tooLarge: boolean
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

const product = (productKey: string) => `/api/v1/products/${encodeURIComponent(productKey)}/modbus-points`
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

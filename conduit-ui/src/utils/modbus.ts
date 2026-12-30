/**
 * Modbus 采集的显示与 CSV 规则（纯函数，V1.1-B）：说明书写法的地址、点表与设备地址的导入导出、失败原因的说明。
 */
import type { AddressSpec, ByteOrder, CollectedDevice, Framing, ModbusArea, ModbusType, PointSpec } from '@/api/collector'
import type { PropertyView } from '@/api/types'
import { t } from '@/i18n'
import { lazyLabels } from '@/i18n/lazyLabels'
import { csvRecords, parseCsv, toCsv } from './csv'

export const AREAS: readonly ModbusArea[] = ['HOLDING_REGISTER', 'INPUT_REGISTER', 'COIL', 'DISCRETE_INPUT']
export const TYPES: readonly ModbusType[] = ['INT16', 'UINT16', 'INT32', 'UINT32', 'FLOAT32', 'BIT', 'INT64', 'UINT64', 'FLOAT64']
export const BYTE_ORDERS: readonly ByteOrder[] = ['ABCD', 'CDAB', 'BADC', 'DCBA']
export const FRAMINGS: readonly Framing[] = ['TCP', 'RTU_OVER_TCP']
export const DEFAULT_ADDRESS: AddressSpec = { host: '', port: 502, framing: 'TCP', unitId: 1, intervalSeconds: 60 }

export const AREA_LABELS: Record<ModbusArea, string> = lazyLabels(AREAS, 'collector.area')
export const TYPE_LABELS: Record<ModbusType, string> = lazyLabels(TYPES, 'collector.type')
export const FRAMING_LABELS: Record<Framing, string> = lazyLabels(FRAMINGS, 'collector.framing')

const ERRORS = ['CONNECT_FAILED', 'TIMEOUT', 'NO_RESPONSE', 'BAD_ADDRESS', 'DEVICE_ERROR', 'BAD_REPLY'] as const
const ERROR_SHORT: Record<string, string> = lazyLabels(ERRORS, 'collector.error')
const ERROR_HINT: Record<string, string> = lazyLabels(ERRORS, 'collector.errorHint')

/** 读取失败的简短原因 */
export function errorText(code: string): string {
  return ERROR_SHORT[code] ?? code
}

/** 读取失败时该检查什么 */
export function errorHint(code: string): string {
  return ERROR_HINT[code] ?? code
}

/** 每个地址是一个位的区：没有数据类型、字节顺序与倍率 */
export function isBitArea(area: ModbusArea): boolean {
  return area === 'COIL' || area === 'DISCRETE_INPUT'
}

/** 占两个以上寄存器或字节可能对调的类型才有字节顺序；位读取时也可能对调，但很少见，不给选 */
export function hasByteOrder(p: Pick<PointSpec, 'area' | 'dataType'>): boolean {
  return !isBitArea(p.area) && p.dataType !== 'BIT'
}

const AREA_DIGIT: Record<ModbusArea, string> = { COIL: '0', DISCRETE_INPUT: '1', INPUT_REGISTER: '3', HOLDING_REGISTER: '4' }

/** 说明书常用的写法：保持寄存器地址 0 为 40001；超过 9999 时为 6 位 */
export function manualAddress(area: ModbusArea, address: number): string {
  return AREA_DIGIT[area] + String(address + 1).padStart(address + 1 > 9999 ? 5 : 4, '0')
}

/** 能采集的测点：不是文本，也不是计算字段 */
export function collectable(p: PropertyView): boolean {
  return p.dataType !== 'TEXT' && !p.expression
}

/** 去掉对这一行没有意义的字段，再提交 */
export function normalizePoint(p: PointSpec): PointSpec {
  const bits = isBitArea(p.area)
  return {
    property: p.property,
    area: p.area,
    address: p.address,
    dataType: bits ? null : (p.dataType ?? 'INT16'),
    byteOrder: hasByteOrder(p) ? (p.byteOrder ?? null) : null,
    bit: !bits && p.dataType === 'BIT' ? (p.bit ?? 0) : null,
    scale: p.scale ?? null,
    offset: p.offset ?? null,
  }
}

const POINT_COLUMNS = ['property', 'area', 'address', 'dataType', 'byteOrder', 'bit', 'scale', 'offset'] as const
const ADDRESS_COLUMNS = ['deviceKey', 'name', 'host', 'port', 'framing', 'unitId', 'intervalSeconds'] as const

/** 导出点表 */
export function pointsCsv(points: PointSpec[]): string {
  return toCsv([[...POINT_COLUMNS], ...points.map((p) => POINT_COLUMNS.map((c) => p[c]))])
}

/** 读取点表 CSV；格式不对时抛出带说明的错误，内容是否合理由服务端检查 */
export function parsePointsCsv(text: string): PointSpec[] {
  return records(text, ['property', 'area', 'address']).map((r, i) => ({
    property: r.property!,
    area: oneOf(r.area!, AREAS, i, 'area'),
    address: number(r.address!, i, 'address')!,
    dataType: r.datatype ? oneOf(r.datatype, TYPES, i, 'dataType') : null,
    byteOrder: r.byteorder ? oneOf(r.byteorder, BYTE_ORDERS, i, 'byteOrder') : null,
    bit: number(r.bit ?? '', i, 'bit', true),
    scale: number(r.scale ?? '', i, 'scale', true),
    offset: number(r.offset ?? '', i, 'offset', true),
  }))
}

/** 导出子设备地址，没有设置的留空，填好后可直接导入 */
export function addressesCsv(devices: CollectedDevice[]): string {
  return toCsv([
    [...ADDRESS_COLUMNS],
    ...devices.map((d) => [d.deviceKey, d.name, d.address?.host, d.address?.port, d.address?.framing, d.address?.unitId, d.address?.intervalSeconds]),
  ])
}

/** 读取子设备地址 CSV：host 为空的行跳过（不改动那台设备） */
export function parseAddressesCsv(text: string): { deviceKey: string; address: AddressSpec }[] {
  return records(text, ['deviceKey', 'host']).flatMap((r, i) =>
    r.host
      ? [
          {
            deviceKey: r.devicekey!,
            address: {
              host: r.host,
              port: number(r.port ?? '', i, 'port', true) ?? DEFAULT_ADDRESS.port,
              framing: r.framing ? oneOf(r.framing, FRAMINGS, i, 'framing') : DEFAULT_ADDRESS.framing,
              unitId: number(r.unitid ?? '', i, 'unitId', true) ?? DEFAULT_ADDRESS.unitId,
              intervalSeconds: number(r.intervalseconds ?? '', i, 'intervalSeconds', true) ?? DEFAULT_ADDRESS.intervalSeconds,
            },
          },
        ]
      : [],
  )
}

export function records(text: string, required: string[]): Record<string, string>[] {
  const rows = parseCsv(text)
  if (!rows || !rows.length) throw new Error(t('collector.csv.unreadable'))
  const parsed = csvRecords(rows, required)
  if ('missing' in parsed) throw new Error(t('collector.csv.missingColumn', { column: parsed.missing }))
  return parsed.records
}

/** 行号按文件算：表头是第 1 行 */
function bad(index: number, column: string): Error {
  return new Error(t('collector.csv.badValue', { row: index + 2, column }))
}

function oneOf<T extends string>(value: string, allowed: readonly T[], index: number, column: string): T {
  const v = value.toUpperCase() as T
  if (!allowed.includes(v)) throw bad(index, column)
  return v
}

export function number(value: string, index: number, column: string, optional: true): number | null
export function number(value: string, index: number, column: string, optional?: false): number
export function number(value: string, index: number, column: string, optional = false): number | null {
  if (value === '' && optional) return null
  const n = Number(value)
  if (value === '' || !Number.isFinite(n)) throw bad(index, column)
  return n
}

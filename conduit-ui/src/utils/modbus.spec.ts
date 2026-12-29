/** Modbus 采集的地址写法与 CSV 导入导出 */
import { describe, expect, it } from 'vitest'
import type { CollectedDevice, PointSpec } from '@/api/collector'
import { parseCsv, toCsv } from './csv'
import { addressesCsv, manualAddress, normalizePoint, parseAddressesCsv, parsePointsCsv, pointsCsv } from './modbus'

const point = (p: Partial<PointSpec>): PointSpec => normalizePoint({ property: 'P', area: 'HOLDING_REGISTER', address: 0, ...p })

describe('csv', () => {
  it('reads quotes, CRLF, BOM and skips empty lines', () => {
    expect(parseCsv('\uFEFFa,"b ""x"", y"\r\n\r\n1,\n')).toEqual([['a', 'b "x", y'], ['1', '']])
    expect(parseCsv('a,"b')).toBeNull()
  })

  it('guards formulas but keeps negative numbers', () => {
    expect(toCsv([['=1+1', '-0.5', -3, null, 'a,b']])).toBe('\uFEFF\'=1+1,-0.5,-3,,"a,b"\r\n')
  })
})

describe('modbus', () => {
  it('shows addresses the way manuals write them', () => {
    expect(manualAddress('HOLDING_REGISTER', 0)).toBe('40001')
    expect(manualAddress('INPUT_REGISTER', 12)).toBe('30013')
    expect(manualAddress('COIL', 3)).toBe('00004')
    expect(manualAddress('HOLDING_REGISTER', 9999)).toBe('410000')
  })

  it('exports points that import back unchanged', () => {
    const points = [
      point({ dataType: 'FLOAT32', byteOrder: 'CDAB', scale: 0.1, offset: -40 }),
      point({ property: 'on', dataType: 'BIT', bit: 3 }),
      point({ property: 'coil', area: 'COIL', address: 7, dataType: 'INT32', byteOrder: 'DCBA' }),
    ]
    expect(points[2]).toMatchObject({ dataType: null, byteOrder: null })
    expect(parsePointsCsv(pointsCsv(points)).map(normalizePoint)).toEqual(points)
  })

  it('names the row and column that cannot be read', () => {
    expect(() => parsePointsCsv('property,area,address\nP,HOLDING_REGISTER,x')).toThrow('第 2 行的 address 不对')
    expect(() => parsePointsCsv('property,area,address\nP,HOLDING,1')).toThrow('第 2 行的 area 不对')
    expect(() => parsePointsCsv('property,address\nP,1')).toThrow('文件缺少 area 列')
  })

  it('leaves devices without a host untouched when importing addresses', () => {
    const device = (deviceKey: string, address: CollectedDevice['address']) => ({ deviceKey, name: deviceKey, address }) as CollectedDevice
    const address = { host: '10.0.0.1', port: 4001, framing: 'RTU_OVER_TCP' as const, unitId: 7, intervalSeconds: 10 }
    expect(parseAddressesCsv(addressesCsv([device('a', address), device('b', null)]))).toEqual([{ deviceKey: 'a', address }])
    expect(parseAddressesCsv('deviceKey,host\nc,plc-1')).toEqual([
      { deviceKey: 'c', address: { host: 'plc-1', port: 502, framing: 'TCP', unitId: 1, intervalSeconds: 60 } },
    ])
  })
})

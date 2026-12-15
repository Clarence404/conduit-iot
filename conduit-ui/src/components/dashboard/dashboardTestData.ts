/** 仪表盘编辑器测试共用数据：设备视图与物模型属性的构造函数（只在 spec 中使用）。 */
import type { DeviceView, PropertyView } from '@/api/types'

/** 最小的设备视图 */
export function deviceView(deviceKey: string, name: string, productKey = 'pk-inv'): DeviceView {
  return { deviceKey, name, productKey, status: 'ENABLED', online: true, lastReportAt: null, createdAt: '' } as DeviceView
}

/** 最小的物模型属性 */
export function propertyView(identifier: string, name: string, dataType: PropertyView['dataType'] = 'DOUBLE', unit: string | null = null): PropertyView {
  return {
    identifier, name, dataType, unit, minValue: null, maxValue: null, decimals: null, enumItems: null, description: null,
    writable: false, createdAt: '', updatedAt: '',
  }
}

/** 分页结果 */
export function page<T>(items: T[]) {
  return { items, total: items.length, page: 1, size: 20 }
}

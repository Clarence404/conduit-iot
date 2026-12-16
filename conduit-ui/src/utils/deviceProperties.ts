/**
 * 仪表盘编辑器用的物模型属性缓存（V0.6-A spec 5.6）：按产品取物模型属性、按设备先取设备所属产品再取属性。
 * 同一产品 / 设备只请求一次（缓存的是 Promise，并发调用共用）；失败的请求从缓存移除，下次重新请求。
 * 编辑器打开配置抽屉时调用 clearPropertyCache，保证每次配置看到的是当前物模型。
 */
import { deviceApi } from '@/api/devices'
import { thingModelApi } from '@/api/thingModel'
import type { PropertyView } from '@/api/types'

const byProduct = new Map<string, Promise<PropertyView[]>>()
const deviceProduct = new Map<string, Promise<string>>()

/** 带失败清除的缓存取值 */
function cached<T>(map: Map<string, Promise<T>>, key: string, load: () => Promise<T>): Promise<T> {
  const hit = map.get(key)
  if (hit) return hit
  const p = load()
  map.set(key, p)
  p.catch(() => {
    if (map.get(key) === p) map.delete(key)
  })
  return p
}

/** 产品的物模型属性 */
export function loadProductProperties(productKey: string): Promise<PropertyView[]> {
  return cached(byProduct, productKey, () => thingModelApi.list(productKey))
}

/** 设备所属的产品 Key；设备不存在或无权时 reject（404） */
export function loadDeviceProduct(deviceKey: string): Promise<string> {
  return cached(deviceProduct, deviceKey, () => deviceApi.get(deviceKey).then((d) => d.productKey))
}

/** 设备所属产品的物模型属性 */
export async function loadDeviceProperties(deviceKey: string): Promise<PropertyView[]> {
  return loadProductProperties(await loadDeviceProduct(deviceKey))
}

/** 清除缓存 */
export function clearPropertyCache(): void {
  byProduct.clear()
  deviceProduct.clear()
}

/**
 * 资产工作台设备表的「数值列」选择（V0.6-A spec 3.3）：按产品存在 localStorage（键 conduit.assets.columns.<productKey>），最多 4 个属性标识。
 * 读出时丢弃不在当前物模型中的标识（属性已删除或改名，Review Focus 5）：这些列静默消失，也不会为它们请求最新值。
 * localStorage 不可用、内容损坏时按「没有选择」处理，写入失败静默忽略（只是偏好，不影响页面）。
 */

/** 每个产品最多选择的数值列个数 */
export const MAX_VALUE_COLUMNS = 4

const KEY_PREFIX = 'conduit.assets.columns.'

/**
 * 读取某产品已选的数值列。
 * @param productKey 产品 Key
 * @param model 该产品物模型中现有的属性标识
 * @returns 按存储顺序、去重、只含 model 中存在的标识，最多 MAX_VALUE_COLUMNS 个；读取失败为空数组
 */
export function loadColumns(productKey: string, model: string[]): string[] {
  let parsed: unknown
  try {
    const raw = localStorage.getItem(KEY_PREFIX + productKey)
    if (!raw) return []
    parsed = JSON.parse(raw)
  } catch {
    return []
  }
  if (!Array.isArray(parsed)) return []
  const known = new Set(model)
  const result: string[] = []
  for (const id of parsed) {
    if (typeof id === 'string' && known.has(id) && !result.includes(id)) result.push(id)
    if (result.length === MAX_VALUE_COLUMNS) break
  }
  return result
}

/**
 * 保存某产品选择的数值列（超过 MAX_VALUE_COLUMNS 个只存前几个）；写入失败（隐私模式、配额满）静默忽略。
 * @param productKey 产品 Key
 * @param identifiers 选择的属性标识，按显示顺序
 */
export function saveColumns(productKey: string, identifiers: string[]): void {
  try {
    localStorage.setItem(KEY_PREFIX + productKey, JSON.stringify(identifiers.slice(0, MAX_VALUE_COLUMNS)))
  } catch {
    // 偏好写不进去不影响当前页面
  }
}

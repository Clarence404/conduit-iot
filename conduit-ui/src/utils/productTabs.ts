/**
 * 产品详情页标签与地址栏参数的互相转换，使标签可被链接、刷新和后退保留：
 * ?tab= 为外层标签；物模型标签内再用 ?model= 区分「属性」「服务」（设备控制标签的引导按钮直接链接到 ?tab=model&model=services）。
 */

import type { LocationQuery, LocationQueryValue } from 'vue-router'

/** 产品详情页的标签：基本信息、物模型、采集点表（V1.1-B）、设备、固件（V0.4-C）、规则（V0.5-B，需告警查看权限）。 */
export type ProductTab = 'basic' | 'model' | 'points' | 'devices' | 'firmware' | 'rules'

const TABS: readonly ProductTab[] = ['basic', 'model', 'points', 'devices', 'firmware', 'rules']
const DEFAULT_TAB: ProductTab = 'basic'

/** 把 ?tab= 解析为产品详情页的标签，未知值回到「基本信息」 */
export function tabFromQuery(value: LocationQueryValue | LocationQueryValue[] | undefined): ProductTab {
  const first = Array.isArray(value) ? value[0] : value
  return TABS.includes(first as ProductTab) ? (first as ProductTab) : DEFAULT_TAB
}

/** 生成切换标签后的 query，保留其他参数；默认标签不写入地址栏；离开物模型标签时去掉 ?model= */
export function tabQuery(current: LocationQuery, tab: ProductTab): LocationQuery {
  const next: LocationQuery = { ...current }
  delete next.tab
  if (tab !== DEFAULT_TAB) {
    next.tab = tab
  }
  if (tab !== 'model') {
    delete next.model
  }
  return next
}

/** 物模型标签内的子标签：属性、服务。 */
export type ModelTab = 'properties' | 'services'

const MODEL_TABS: readonly ModelTab[] = ['properties', 'services']
const DEFAULT_MODEL_TAB: ModelTab = 'properties'

/** 把 ?model= 解析为物模型子标签；重复参数取第一个，未知值回到「属性」 */
export function modelTabFromQuery(value: LocationQueryValue | LocationQueryValue[] | undefined): ModelTab {
  const first = Array.isArray(value) ? value[0] : value
  return MODEL_TABS.includes(first as ModelTab) ? (first as ModelTab) : DEFAULT_MODEL_TAB
}

/** 生成切换物模型子标签后的 query，保留其他参数；默认子标签不写入地址栏 */
export function modelTabQuery(current: LocationQuery, tab: ModelTab): LocationQuery {
  const next: LocationQuery = { ...current }
  delete next.model
  if (tab !== DEFAULT_MODEL_TAB) {
    next.model = tab
  }
  return next
}

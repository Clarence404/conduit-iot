/**
 * 配置导入导出 REST 调用与类型（V0.7-C，/api/v1/config-export 与 /api/v1/config-import，与服务端 ConfigTransferDtos 一致；
 * 需要租户级 config.transfer）。文件内容原样送给服务端，前端只看格式名与各类数量。
 */
import { fetchFile, type ExportFile } from './exports'
import { http } from './client'

/** 可选择导出的内容 */
export const CONFIG_SECTIONS = ['ORGANIZATION', 'PRODUCTS', 'ALARM_RULES', 'DASHBOARDS', 'REPORT_SCHEDULES', 'ROLES'] as const
export type ConfigSection = (typeof CONFIG_SECTIONS)[number]

/** 已存在的配置：保留现有的 / 用文件覆盖 */
export type ImportMode = 'KEEP' | 'OVERWRITE'
/** 处理结果，顺序即表格中的先后 */
export const CONFIG_ACTIONS = ['PROBLEM', 'CREATE', 'UPDATE', 'SKIP', 'UNCHANGED'] as const
export type ConfigAction = (typeof CONFIG_ACTIONS)[number]
export type ConfigType =
  | 'CUSTOMER' | 'PROJECT' | 'SITE' | 'ASSET' | 'ROLE' | 'PRODUCT' | 'ALARM_RULE' | 'DASHBOARD' | 'REPORT_SCHEDULE'

export interface ConfigItem {
  type: ConfigType
  /** 编码、产品 Key 或角色键；只有名称的为 null */
  key: string | null
  name: string | null
  action: ConfigAction
  code: string | null
  problems: { field: string | null; message: string }[]
  notes: string[]
}

export interface ImportResult {
  applied: boolean
  /** 结果摘要，导入时原样带回；结果与预览不同时服务端 409 */
  digest: string
  sourceTenant: string | null
  exportedAt: string | null
  counts: Record<ConfigAction, number>
  items: ConfigItem[]
}

export interface ImportInput {
  /** 导出文件解析后的内容 */
  file: unknown
  mode: ImportMode
  enableRules: boolean
}

/** 大文件逐项执行，比缺省超时长 */
const TIMEOUT = 300_000

export const configTransferApi = {
  export: (sections: ConfigSection[], products: string[]): Promise<ExportFile> =>
    fetchFile('/api/v1/config-export', { sections: sections.join(','), ...(products.length ? { products: products.join(',') } : {}) }, 'conduit-config.json'),
  preview: (input: ImportInput) =>
    http.post<ImportResult>('/api/v1/config-import/preview', input, { timeout: TIMEOUT }).then((r) => r.data),
  apply: (input: ImportInput, digest: string) =>
    http.post<ImportResult>('/api/v1/config-import', { ...input, digest }, { timeout: TIMEOUT }).then((r) => r.data),
}

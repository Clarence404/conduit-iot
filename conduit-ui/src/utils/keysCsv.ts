/**
 * 批量导入的 CSV 生成（纯函数，V0.4-B spec 3）：导入结果的密钥文件、文件名与导入模板。
 * 密钥文件带 UTF-8 BOM（Excel 直接打开不乱码），CRLF 换行，按 RFC 4180 加引号；以 =、+、-、@、制表符、回车开头的单元格前加单引号，
 * 防止表格软件把名称当公式执行。文件只在浏览器内生成，不经服务器落盘。
 */
import type { CreatedDevice } from '@/api/types'
import { t } from '@/i18n'

const BOM = '\uFEFF'
const CRLF = '\r\n'
/** 表格软件会当作公式开头的字符 */
const FORMULA_START = /^[=+\-@\t\r]/

/** 一个单元格：先防公式注入，再按 RFC 4180 处理逗号、引号与换行 */
function cell(value: string | null | undefined): string {
  let v = value ?? ''
  if (FORMULA_START.test(v)) v = `'${v}`
  return /[",\r\n]/.test(v) ? `"${v.replace(/"/g, '""')}"` : v
}

/** 若干行拼成带 BOM 的 CSV 文本，每行以 CRLF 结束 */
function toCsv(rows: (string | null | undefined)[][]): string {
  return BOM + rows.map((r) => r.map(cell).join(',') + CRLF).join('')
}

/**
 * 导入结果的密钥文件：表头 deviceKey,name,siteCode,assetCode,deviceSecret，每台设备一行。
 * @param devices 提交响应里创建的设备（含明文密钥）
 */
export function buildKeysCsv(devices: CreatedDevice[]): string {
  return toCsv([
    ['deviceKey', 'name', 'siteCode', 'assetCode', 'deviceSecret'],
    ...devices.map((d) => [d.deviceKey, d.name, d.siteCode, d.assetCode, d.deviceSecret]),
  ])
}

/** 密钥文件名：<前缀>-<产品名>-<yyyyMMddHHmmss>.csv（本地时间；产品名中文件名不允许的字符替换为下划线） */
export function keysCsvFilename(productName: string, at: Date = new Date()): string {
  const p = (n: number) => String(n).padStart(2, '0')
  const ts = `${at.getFullYear()}${p(at.getMonth() + 1)}${p(at.getDate())}${p(at.getHours())}${p(at.getMinutes())}${p(at.getSeconds())}`
  const safe = productName.replace(/[\/:*?"<>|]/g, '_')
  return `${t('deviceImport.keysFilePrefix')}-${safe}-${ts}.csv`
}

/**
 * 导入模板：表头 name,siteCode,assetCode,deviceKey,gatewayKey（最后一列可选，填网关的设备 Key 即导入后绑定为其子设备）与两行示例（文件名与示例按当前界面语言）。
 * 第一行只填名称（归入默认站点、由平台生成 Key）；第二行指定默认站点与自定义 Key（如出厂序列号）。
 */
export function importTemplateCsv(): string {
  return toCsv([
    ['name', 'siteCode', 'assetCode', 'deviceKey', 'gatewayKey'],
    [t('deviceImport.templateExample1'), '', '', '', ''],
    [t('deviceImport.templateExample2'), 'default', '', 'SN20261204001', ''],
  ])
}

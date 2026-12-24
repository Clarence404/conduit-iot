/**
 * 浏览器内生成的 CSV 中的中文：密钥文件名前缀、导入模板文件名与示例行。国际化 B 处理（与服务端 CSV 输出一起做英文版），
 * 故本文件永久豁免中文守护测试（i18n/noHardcodedChinese.spec.ts）。
 */

/** 密钥文件名前缀 */
export const KEYS_FILE_PREFIX = '设备密钥'

/** 导入模板的下载文件名 */
export const TEMPLATE_FILENAME = '设备导入模板.csv'

/** 导入模板的示例行（列序同表头 name,siteCode,assetCode,deviceKey,gatewayKey） */
export const TEMPLATE_EXAMPLES: string[][] = [
  ['1号楼配电室 电表01', '', '', '', ''],
  ['1号楼配电室 电表02（自定义 Key）', 'default', '', 'SN20261204001', ''],
]

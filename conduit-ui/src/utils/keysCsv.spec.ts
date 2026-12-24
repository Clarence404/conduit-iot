/** keysCsv 的单元测试：导入结果密钥 CSV（BOM、表头、CRLF、RFC 4180 引号、防公式注入）、文件名与导入模板。 */
import { afterEach, describe, expect, it } from 'vitest'
import type { CreatedDevice } from '@/api/types'
import { setLocale } from '@/i18n'
import { buildKeysCsv, importTemplateCsv, keysCsvFilename } from './keysCsv'

function created(patch: Partial<CreatedDevice> = {}): CreatedDevice {
  return { deviceKey: 'xb-imp-001', name: '东区1号阵列 逆变器01', siteCode: 'demo-site-1', assetCode: null, deviceSecret: 's3cret', ...patch }
}

describe('buildKeysCsv', () => {
  it('startsWithBom', () => {
    const csv = buildKeysCsv([created()])
    expect(csv.charCodeAt(0)).toBe(0xfeff)
    const lines = csv.slice(1).split('\r\n')
    expect(lines[0]).toBe('deviceKey,name,siteCode,assetCode,deviceSecret')
    expect(lines[1]).toBe('xb-imp-001,东区1号阵列 逆变器01,demo-site-1,,s3cret')
    // 末行以 CRLF 结束
    expect(csv.endsWith('\r\n')).toBe(true)
  })

  it('quotesCommasAndNewlines', () => {
    const csv = buildKeysCsv([created({ name: '甲,乙 "丙"\n第二行' })])
    expect(csv).toContain('"甲,乙 ""丙""\n第二行"')
  })

  it('escapesFormulaLikeCells', () => {
    const csv = buildKeysCsv([
      created({ name: '=1+1' }),
      created({ name: '+SUM(A1)' }),
      created({ name: '-2' }),
      created({ name: '@cmd' }),
      created({ name: '\tx' }),
      created({ name: '\rx' }),
    ])
    const body = csv.slice(1)
    expect(body).toContain(",'=1+1,")
    expect(body).toContain(",'+SUM(A1),")
    expect(body).toContain(",'-2,")
    expect(body).toContain(",'@cmd,")
    expect(body).toContain(",'\tx,")
    // 以回车开头的单元格既加单引号，又因含回车而加双引号
    expect(body).toContain(',"\'\rx",')
  })
})

describe('keysCsvFilename', () => {
  it('names the file after the product and the local time', () => {
    expect(keysCsvFilename('光伏逆变器', new Date(2026, 11, 4, 9, 5, 7))).toBe('设备密钥-光伏逆变器-20261204090507.csv')
  })

  it('replaces characters that are not allowed in file names', () => {
    expect(keysCsvFilename('a/b:c', new Date(2026, 0, 1, 0, 0, 0))).toBe('设备密钥-a_b_c-20260101000000.csv')
  })
})

describe('importTemplateCsv', () => {
  it('has the header and two Chinese example rows', () => {
    const lines = importTemplateCsv().replace(/^﻿/, '').trim().split('\r\n')
    expect(lines[0]).toBe('name,siteCode,assetCode,deviceKey,gatewayKey')
    expect(lines).toHaveLength(3)
    expect(lines[1]).toMatch(/[一-龥]/)
    expect(lines[2]).toMatch(/[一-龥]/)
  })
})

describe('importTemplateCsv gatewayKey column (V0.4-D)', () => {
  it('ends with the optional gatewayKey column and keeps every row aligned', () => {
    const lines = importTemplateCsv().replace(/^﻿/, '').trim().split('\r\n')
    expect(lines[0]).toBe('name,siteCode,assetCode,deviceKey,gatewayKey')
    for (const l of lines) expect(l.split(',')).toHaveLength(5)
  })
})

describe('English interface', () => {
  afterEach(() => setLocale('zh-CN', { persist: false }))

  it('uses English file name prefix and example rows', () => {
    setLocale('en', { persist: false })
    expect(keysCsvFilename('Meter', new Date(2026, 0, 1, 0, 0, 0))).toBe('device-secrets-Meter-20260101000000.csv')
    expect(importTemplateCsv()).not.toMatch(/[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]/)
  })
})

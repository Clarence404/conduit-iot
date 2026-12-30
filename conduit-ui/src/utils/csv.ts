/**
 * CSV 读写（纯函数，RFC 4180）：读时认得引号、CRLF 与 BOM；写时带 BOM，以 = + - @ 开头的单元格防公式注入
 * （纯数字的负数除外，否则导出再导入就变样了）。
 */
const FORMULA_START = /^[=+\-@\t\r]/

/** 解析成行与单元格，跳过空行；引号没有闭合时返回 null */
export function parseCsv(text: string): string[][] | null {
  const rows: string[][] = []
  let row: string[] = []
  let cell = ''
  let quoted = false
  const s = text.replace(/^\uFEFF/, '')
  const endRow = () => {
    row.push(cell)
    cell = ''
    if (row.some((c) => c.trim() !== '')) rows.push(row.map((c) => c.trim()))
    row = []
  }
  for (let i = 0; i < s.length; i++) {
    const c = s[i]!
    if (quoted) {
      if (c !== '"') cell += c
      else if (s[i + 1] === '"') {
        cell += '"'
        i++
      } else quoted = false
    } else if (c === '"' && cell === '') quoted = true
    else if (c === ',') {
      row.push(cell)
      cell = ''
    } else if (c === '\n') endRow()
    else if (c !== '\r') cell += c
  }
  if (quoted) return null
  if (cell !== '' || row.length) endRow()
  return rows
}

/** 按表头取列：返回每行「列名 → 值」，列名不区分大小写；表头缺 required 里的列时返回缺的列名 */
export function csvRecords(rows: string[][], required: string[]): { missing: string } | { records: Record<string, string>[] } {
  const header = (rows[0] ?? []).map((h) => h.toLowerCase())
  const missing = required.find((r) => !header.includes(r.toLowerCase()))
  if (missing) return { missing }
  return {
    records: rows.slice(1).map((r) => Object.fromEntries(header.map((h, i) => [h, r[i] ?? '']))),
  }
}

/** 写成带 BOM 的 CSV 文本 */
export function toCsv(rows: (string | number | null | undefined)[][]): string {
  const cell = (value: string | number | null | undefined) => {
    let v = value === null || value === undefined ? '' : String(value)
    if (FORMULA_START.test(v) && Number.isNaN(Number(v))) v = `'${v}`
    return /[",\r\n]/.test(v) ? `"${v.replace(/"/g, '""')}"` : v
  }
  return '\uFEFF' + rows.map((r) => r.map(cell).join(',') + '\r\n').join('')
}

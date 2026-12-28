/**
 * 接入说明中英文两份的结构一致性（国际化 B spec 第 7 节）：只改一份就失败。
 * 比对章节（级别与编号）、每节的代码块 / 表格行 / 列表项数量、代码内容与链接目标；英文版不得含中文。
 */
import { describe, expect, it } from 'vitest'
import deviceZh from '../../../../docs/guides/zh/device-integration.md?raw'
import apiZh from '../../../../docs/guides/zh/open-api.md?raw'
import deviceEn from '../../../../docs/guides/en/device-integration.md?raw'
import apiEn from '../../../../docs/guides/en/open-api.md?raw'

const HAN = /[\u3000-\u303f\u3400-\u9fff\uff00-\uffef]/

interface Section {
  heading: string
  code: string[][]
  tableRows: number
  listItems: number
}

/** 按标题切分；标题只留级别与编号（文字两份不同） */
function sections(md: string): Section[] {
  const out: Section[] = []
  let fence: string[] | null = null
  for (const line of md.replace(/\r\n/g, '\n').split('\n')) {
    const current = out[out.length - 1]
    if (/^\s*```/.test(line)) {
      if (fence) {
        current.code.push(fence)
        fence = null
      } else fence = [line.trim()]
      continue
    }
    if (fence) {
      fence.push(line)
      continue
    }
    const h = /^(#{1,6})\s+(\d+(?:\.\d+)*)?/.exec(line)
    if (h) out.push({ heading: `${h[1]} ${h[2] ?? ''}`.trim(), code: [], tableRows: 0, listItems: 0 })
    else if (current && /^\s*\|/.test(line)) current.tableRows++
    else if (current && /^\s*(?:[-*]|\d+\.)\s/.test(line)) current.listItems++
  }
  return out
}

/** 链接目标（不含锚点；两份互链与图片路径归一到文件名） */
function links(md: string): string[] {
  return [...md.matchAll(/\]\(([^)\s]+)\)/g)].map((m) => m[1].replace(/#.*$/, '').replace(/^(?:\.\.\/)+/, ''))
}

/** 去掉行尾的 # 注释 */
const uncomment = (line: string) => line.replace(/(^|\s)#.*$/, '').trimEnd()

/** 代码部分逐字相同（注释不比）；代码里仍含中文的行（示例名称）只要求英文版同一行也有内容 */
function expectSameCode(zh: string[], en: string[], where: string) {
  expect(en.length, `${where} 行数`).toBe(zh.length)
  zh.forEach((line, i) => {
    if (!HAN.test(uncomment(line))) expect(uncomment(en[i]), `${where} 第 ${i} 行`).toBe(uncomment(line))
    if (HAN.test(line)) expect(en[i].trim(), `${where} 第 ${i} 行`).not.toBe('')
    else expect(en[i], `${where} 第 ${i} 行`).toBe(line)
  })
}

describe.each([
  ['device-integration', deviceZh, deviceEn],
  ['open-api', apiZh, apiEn],
])('%s', (_name, zh, en) => {
  it('has the same sections', () => {
    expect(sections(en).map((s) => s.heading)).toEqual(sections(zh).map((s) => s.heading))
  })

  it('has the same blocks and code in every section', () => {
    const e = sections(en)
    sections(zh).forEach((z, i) => {
      const where = `第 ${i} 节「${z.heading}」`
      expect(e[i].tableRows, `${where} 表格行`).toBe(z.tableRows)
      expect(e[i].listItems, `${where} 列表项`).toBe(z.listItems)
      expect(e[i].code.length, `${where} 代码块`).toBe(z.code.length)
      z.code.forEach((c, k) => expectSameCode(c, e[i].code[k], `${where} 代码块 ${k}`))
    })
  })

  it('links to the same targets', () => {
    expect(links(en)).toEqual(links(zh))
  })

  it('has no Chinese in the English version', () => {
    const left = en.split('\n').filter((l) => HAN.test(l))
    expect(left).toEqual([])
  })
})

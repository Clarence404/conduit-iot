/**
 * assetColumns 单元测试（V0.6-A spec 3.3）：工作台数值列选择存 localStorage（键 conduit.assets.columns.<productKey>），
 * 读时丢弃物模型里已删除 / 改名的标识（Review Focus 5）、最多 4 个、存储读写失败按空处理。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { loadColumns, MAX_VALUE_COLUMNS, saveColumns } from './assetColumns'

const KEY = 'conduit.assets.columns.pk1'

describe('assetColumns', () => {
  beforeEach(() => localStorage.clear())
  afterEach(() => vi.restoreAllMocks())

  it('staleStoredColumnsIgnored', () => {
    // 存的 old 已从物模型删除（或改名），读出时静默丢弃，顺序保持
    localStorage.setItem(KEY, JSON.stringify(['pac', 'old', 'eday']))
    expect(loadColumns('pk1', ['eday', 'pac', 'temp'])).toEqual(['pac', 'eday'])
    // 非字符串、重复项同样丢弃
    localStorage.setItem(KEY, JSON.stringify(['pac', 3, 'pac', null]))
    expect(loadColumns('pk1', ['pac'])).toEqual(['pac'])
    // 各产品分开存
    expect(loadColumns('pk2', ['pac'])).toEqual([])
  })

  it('atMostFour', () => {
    saveColumns('pk1', ['a', 'b', 'c', 'd', 'e'])
    expect(JSON.parse(localStorage.getItem(KEY)!)).toEqual(['a', 'b', 'c', 'd'])
    localStorage.setItem(KEY, JSON.stringify(['a', 'b', 'c', 'd', 'e']))
    expect(loadColumns('pk1', ['a', 'b', 'c', 'd', 'e'])).toHaveLength(MAX_VALUE_COLUMNS)
    expect(MAX_VALUE_COLUMNS).toBe(4)
  })

  it('storageFailureGivesEmpty', () => {
    localStorage.setItem(KEY, '{not json')
    expect(loadColumns('pk1', ['pac'])).toEqual([])
    localStorage.setItem(KEY, JSON.stringify({ pac: true }))
    expect(loadColumns('pk1', ['pac'])).toEqual([])
    vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
      throw new Error('denied')
    })
    expect(loadColumns('pk1', ['pac'])).toEqual([])
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new Error('quota')
    })
    expect(() => saveColumns('pk1', ['pac'])).not.toThrow()
  })
})

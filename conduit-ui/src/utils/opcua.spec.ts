import { describe, expect, it } from 'vitest'
import type { BrowseNode } from '@/api/collector'
import type { PropertyView } from '@/api/types'
import { groupFingerprint, matchProperty, nodesCsv, opcuaHint, parseNodesCsv, withPlaceholder } from './opcua'

const variable = (name: string) => ({ node: 'ns=2;s=x', name, variable: true, children: false }) as BrowseNode
const property = (identifier: string, name: string) => ({ identifier, name, dataType: 'DOUBLE' }) as PropertyView

describe('opcua', () => {
  it('replaces every occurrence of the device name, and nothing when it is empty', () => {
    expect(withPlaceholder('ns=3;s="Pump01"."Pump01_T"', 'Pump01')).toBe('ns=3;s="{id}"."{id}_T"')
    expect(withPlaceholder('ns=3;s=a.b(1)', 'b(1)')).toBe('ns=3;s=a.{id}')
    expect(withPlaceholder('ns=3;s=a', '')).toBe('ns=3;s=a')
  })

  it('matches variables by identifier or name, skipping used properties', () => {
    const list = [property('press', '出口压力'), property('run', '运行状态')]
    expect(matchProperty(variable('Press'), list, new Set())).toBe('press')
    expect(matchProperty(variable('运行状态'), list, new Set())).toBe('run')
    expect(matchProperty(variable('Press'), list, new Set(['press']))).toBeNull()
  })

  it('round-trips point tables whose nodes contain quotes and commas', () => {
    const points = [{ property: 'a', node: 'ns=3;s="{id}"."T,1"', scale: 0.1, offset: null }, { property: 'b', node: 'i=7', scale: null, offset: -2 }]
    expect(parseNodesCsv(nodesCsv(points))).toEqual(points)
  })

  it('groups fingerprints and falls back to the code for unknown reasons', () => {
    expect(groupFingerprint('ab12cd34ef')).toBe('AB12 CD34 EF')
    expect(opcuaHint('SOMETHING_NEW')).toBe('SOMETHING_NEW')
  })
})

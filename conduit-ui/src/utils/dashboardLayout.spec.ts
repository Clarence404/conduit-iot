/**
 * dashboardLayout 单元测试（V0.6-A spec 5.2、5.6）：布局校验与服务端同口径（可选字段显式 null 视为未给）、
 * 时间范围解析（query 覆盖看板设置，无效 query 回退到看板设置，Review Focus 4）、重叠判断与向上压紧。
 */
import { describe, expect, it } from 'vitest'
import type { LocationQuery } from 'vue-router'
import { compact, moveWidget, nextWidgetId, overlaps, placeAtBottom, resizeWidget, resolveRange, snap, validateLayout, widgetTypeLabel, rangeLabel, refreshLabel, type Layout, type Widget } from './dashboardLayout'

const NOW = 1_765_800_000_000
const HOUR = 3_600_000
const DAY = 24 * HOUR
import { setLocale } from '@/i18n'

function text(id: string, x: number, y: number, w = 4, h = 2): Widget {
  return { id, type: 'TEXT', x, y, w, h, config: { text: 't' } }
}

function layout(widgets: Widget[], settings: Layout['settings'] = { timeRange: { preset: '24h' }, refresh: '30s' }): Layout {
  return { schema: 1, settings, widgets }
}

describe('resolveRange', () => {
  const board = { timeRange: { preset: '24h' as const }, refresh: '30s' as const }

  it('resolveRangeFromQuery', () => {
    expect(resolveRange(board, { range: '1h' }, NOW)).toEqual({ from: NOW - HOUR, to: NOW, source: 'query' })
    expect(resolveRange(board, { from: String(NOW - 2 * HOUR), to: String(NOW) }, NOW)).toEqual({
      from: NOW - 2 * HOUR,
      to: NOW,
      source: 'query',
    })
  })

  it('uses the board setting without query, and the 24h default without settings', () => {
    expect(resolveRange(board, {}, NOW)).toEqual({ from: NOW - DAY, to: NOW, source: 'board' })
    expect(resolveRange({ timeRange: { from: 1000, to: 1000 + HOUR } }, {}, NOW)).toEqual({ from: 1000, to: 1000 + HOUR, source: 'board' })
    expect(resolveRange(undefined, {}, NOW)).toEqual({ from: NOW - DAY, to: NOW, source: 'board' })
  })

  it('invalidRangeQueryFallsBackToBoardSetting', () => {
    const fallback = { from: NOW - DAY, to: NOW, source: 'board' }
    const bad: LocationQuery[] = [
      { range: '99d' },
      { from: String(NOW), to: String(NOW) },
      { from: String(NOW), to: String(NOW - HOUR) },
      { from: String(NOW - 31 * DAY), to: String(NOW) },
      { from: String(NOW - 30_000), to: String(NOW) },
      { from: 'abc', to: String(NOW) },
      { from: String(NOW - HOUR) },
      { from: '1.5', to: String(NOW) },
    ]
    for (const q of bad) expect(resolveRange(board, q, NOW), JSON.stringify(q)).toEqual(fallback)
  })
})

describe('overlapsAndCompact', () => {
  it('overlapsAndCompact', () => {
    expect(overlaps(text('a', 0, 0), text('b', 2, 1))).toBe(true)
    // 边相接不算重叠
    expect(overlaps(text('a', 0, 0), text('b', 4, 0))).toBe(false)
    expect(overlaps(text('a', 0, 0), text('b', 0, 2))).toBe(false)

    const out = compact([text('c', 0, 10), text('a', 0, 3), text('b', 4, 7)])
    const pos = Object.fromEntries(out.map((w) => [w.id, [w.x, w.y]]))
    expect(pos).toEqual({ a: [0, 0], b: [4, 0], c: [0, 2] })
    for (let i = 0; i < out.length; i++) for (let j = 0; j < i; j++) expect(overlaps(out[i], out[j])).toBe(false)
  })
})

describe('validateLayout', () => {
  it('accepts a valid layout and treats explicit null optionals as absent', () => {
    const l = {
      schema: null,
      settings: { timeRange: null, refresh: null },
      widgets: [
        {
          id: 'v1',
          type: 'VALUE',
          title: null,
          x: 0,
          y: 0,
          w: 6,
          h: 4,
          config: { deviceKey: 'dk1', property: 'pac', unit: null, decimals: null, thresholds: { direction: 'ABOVE', warning: 1, critical: null } },
        },
        { id: 'a1', type: 'ALARM_LIST', x: 6, y: 0, w: 6, h: 4, config: { scope: { type: 'TENANT', code: null }, severities: null, limit: null } },
        { id: 'u1', type: 'VALUE', x: 12, y: 0, w: 6, h: 4, config: { deviceKey: 'dk1', property: 'pac', unit: '' } },
      ],
    } as unknown as Layout
    expect(validateLayout(l)).toBeNull()
  })

  it('rejects inherited Object property names as unknown widget types instead of throwing', () => {
    for (const type of ['constructor', 'toString', '__proto__', 'hasOwnProperty']) {
      expect(validateLayout(layout([{ ...text('a', 0, 0), type } as never]))).toBe('widgets[0].type 未知的组件类型')
    }
  })

  it('rejects the same things the server rejects, naming the first error', () => {
    expect(validateLayout(layout([text('a', 0, 0), text('b', 2, 1)]))).toContain('重叠')
    expect(validateLayout(layout([text('a', 22, 0)]))).toContain('右边界')
    expect(validateLayout(layout([text('a', 0, 0), text('a', 10, 0)]))).toContain('重复')
    expect(validateLayout(layout(Array.from({ length: 31 }, (_, i) => text(`w${i}`, 0, i * 2))))).toContain('30')
    expect(validateLayout(layout([{ ...text('a', 0, 0), w: 1 }]))).toContain('widgets[0].w')
    expect(validateLayout(layout([{ ...text('a', 0, 0), x: 1.5 } as Widget]))).toContain('widgets[0].x')
    expect(validateLayout(layout([text('a', 0, 0)], { timeRange: { from: 0, to: 1000 }, refresh: '30s' }))).toContain('跨度')
    expect(validateLayout(layout([{ id: 'g', type: 'GAUGE', x: 0, y: 0, w: 4, h: 4, config: { deviceKey: 'd', property: 'p', min: 5, max: 5 } }]))).toContain('上限')
    expect(validateLayout(layout([{ id: 'v', type: 'VALUE', x: 0, y: 0, w: 4, h: 4, config: { deviceKey: 'd', property: 'p', thresholds: { direction: 'ABOVE' } } }]))).toContain('warning')
    expect(validateLayout(layout([{ id: 'v', type: 'VALUE', x: 0, y: 0, w: 4, h: 4, config: { deviceKey: 'd', property: 'p', extra: 1 } as never }]))).toContain('未知字段')
    expect(validateLayout(layout([{ id: 'v', type: 'VALUE', x: 0, y: 0, w: 4, h: 4, config: { deviceKey: null, property: 'p' } as never }]))).toContain('deviceKey')
    expect(validateLayout(layout([{ id: 's', type: 'DEVICE_STATUS', x: 0, y: 0, w: 4, h: 4, config: { scope: { type: 'SITE' } } }]))).toContain('scope.code')
    expect(validateLayout(layout([{ id: 't', type: 'TEXT', x: 0, y: 0, w: 4, h: 4, config: { text: 'x'.repeat(2001) } }]))).toContain('2000')
  })
})

describe('grid editing helpers', () => {
  const ws: Widget[] = [
    { id: 'a', type: 'TEXT', x: 0, y: 0, w: 6, h: 4, config: { text: 'A' } },
    { id: 'b', type: 'TEXT', x: 6, y: 0, w: 6, h: 4, config: { text: 'B' } },
  ]

  it('snap rounds a pixel offset to whole cells', () => {
    expect(snap(0, 40)).toBe(0)
    expect(snap(59, 40)).toBe(1)
    expect(snap(61, 40)).toBe(2)
    expect(snap(-61, 40)).toBe(-2)
  })

  it('moveWidget moves to a free spot and returns a new array', () => {
    const moved = moveWidget(ws, 'a', 0, 4)
    expect(moved).not.toBeNull()
    expect(moved!.find((w) => w.id === 'a')).toMatchObject({ x: 0, y: 4 })
    expect(ws[0].y).toBe(0)
  })

  it('moveWidget rejects overlap and out-of-bounds positions', () => {
    expect(moveWidget(ws, 'a', 4, 0)).toBeNull()
    expect(moveWidget(ws, 'a', 19, 0)).toBeNull()
    expect(moveWidget(ws, 'a', -1, 0)).toBeNull()
    expect(moveWidget(ws, 'a', 0, 200)).toBeNull()
    expect(moveWidget(ws, 'zz', 0, 10)).toBeNull()
  })

  it('resizeWidget rejects overlap and sizes outside 2～24 or past the right edge', () => {
    expect(resizeWidget(ws, 'a', 4, 6)!.find((w) => w.id === 'a')).toMatchObject({ w: 4, h: 6 })
    expect(resizeWidget(ws, 'a', 7, 4)).toBeNull()
    expect(resizeWidget(ws, 'a', 1, 4)).toBeNull()
    expect(resizeWidget(ws, 'b', 19, 4)).toBeNull()
    expect(resizeWidget(ws, 'a', 6, 25)).toBeNull()
  })

  it('placeAtBottom puts a new widget below everything', () => {
    expect(placeAtBottom([], 6, 4)).toEqual({ x: 0, y: 0 })
    expect(placeAtBottom(ws, 6, 4)).toEqual({ x: 0, y: 4 })
    expect(placeAtBottom([{ ...ws[0], y: 198, h: 2 }], 6, 4)).toBeNull()
  })

  it('nextWidgetId never collides', () => {
    expect(nextWidgetId([])).toBe('w-1')
    expect(nextWidgetId([{ ...ws[0], id: 'w-1' }, { ...ws[1], id: 'w-3' }])).toBe('w-4')
  })

  it('labels follow the locale after switching', () => {
    expect(widgetTypeLabel('BAR')).toBe('柱状图')
    expect(rangeLabel('1h')).toBe('最近 1 小时')
    expect(refreshLabel('off')).toBe('不自动刷新')
    const bad: Layout = { widgets: [{ id: 'a', type: 'TEXT', x: 0, y: 0, w: 1, h: 4, config: { text: 'x' } }] }
    expect(validateLayout(bad)).toBe('widgets[0].w 须为 2～24 的整数')
    setLocale('en', { persist: false })
    expect(widgetTypeLabel('BAR')).toBe('Bar chart')
    expect(rangeLabel('1h')).toBe('Last 1 hour')
    expect(refreshLabel('off')).toBe('No auto refresh')
    expect(validateLayout(bad)).toBe('widgets[0].w must be an integer from 2 to 24')
  })
})

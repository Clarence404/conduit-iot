/** screenScale 测试（V0.6-A spec 5.6）：按 1920 × 1080 设计尺寸等比缩放，非 16:9 视口居中留黑边。 */
import { describe, expect, it } from 'vitest'
import { SCREEN_HEIGHT, SCREEN_WIDTH, screenScale } from './screenScale'

describe('screenScale', () => {
  it('fills a 16:9 viewport exactly', () => {
    expect(screenScale(1920, 1080)).toEqual({ scale: 1, offsetX: 0, offsetY: 0 })
    expect(screenScale(3840, 2160)).toEqual({ scale: 2, offsetX: 0, offsetY: 0 })
  })

  it('letterboxesNon16by9', () => {
    // 4:3：宽度受限，上下留黑边
    const tall = screenScale(1600, 1200)
    expect(tall.scale).toBeCloseTo(1600 / SCREEN_WIDTH)
    expect(tall.offsetX).toBe(0)
    expect(tall.offsetY).toBeCloseTo((1200 - SCREEN_HEIGHT * tall.scale) / 2)
    expect(tall.offsetY).toBeGreaterThan(0)
    // 超宽：高度受限，左右留黑边
    const wide = screenScale(2560, 1080)
    expect(wide.scale).toBe(1)
    expect(wide.offsetX).toBe(320)
    expect(wide.offsetY).toBe(0)
  })

  it('never returns a non-positive scale for a degenerate viewport', () => {
    expect(screenScale(0, 0).scale).toBeGreaterThan(0)
  })
})

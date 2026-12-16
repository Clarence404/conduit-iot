/**
 * 大屏缩放（V0.6-A spec 5.6）：大屏按 1920 × 1080 设计宽高排版，再按视口等比缩放（transform: scale），
 * 非 16:9 的视口居中、两侧或上下留黑边。网格行高随整体缩放，不单独计算。
 */

/** 设计宽高 */
export const SCREEN_WIDTH = 1920
export const SCREEN_HEIGHT = 1080

/**
 * 计算缩放比例与居中偏移。
 * @param viewportW 视口宽（px）
 * @param viewportH 视口高（px）
 * @returns scale 为等比缩放比例（取宽、高两个比例中较小者）；offsetX / offsetY 为缩放后舞台左上角在视口中的位置（黑边宽度）
 */
export function screenScale(viewportW: number, viewportH: number): { scale: number; offsetX: number; offsetY: number } {
  const raw = Math.min(viewportW / SCREEN_WIDTH, viewportH / SCREEN_HEIGHT)
  // 视口尚未布局（0 × 0）时按 1 处理，避免 scale(0) 让页面整个不可见
  const scale = Number.isFinite(raw) && raw > 0 ? raw : 1
  return {
    scale,
    offsetX: Math.max(0, (viewportW - SCREEN_WIDTH * scale) / 2),
    offsetY: Math.max(0, (viewportH - SCREEN_HEIGHT * scale) / 2),
  }
}

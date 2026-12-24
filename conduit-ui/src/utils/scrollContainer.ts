/**
 * 页内滚动区的滚动工具（接入中心：标签栏固定、只有标签内容区滚动）。
 * 滚动只作用于给定的滚动容器，不用 scrollIntoView（它会连带滚动外层 el-main 等全部可滚动祖先）；
 * 环境不支持 Element.scrollTo 时直接设置 scrollTop。滚动事件以 requestAnimationFrame 节流。
 */

/** 标题滚到容器顶部时与上边缘保留的距离（像素），与标题的 scroll-margin-top（--cd-space-4）一致 */
export const HEADING_GAP = 16

/** 把容器平滑滚动到指定位置（不支持 scrollTo 时直接跳到该位置） */
export function scrollContainerTo(container: HTMLElement, top: number): void {
  const target = Math.max(0, Math.round(top))
  if (typeof container.scrollTo === 'function') container.scrollTo({ top: target, behavior: 'smooth' })
  else container.scrollTop = target
}

/** 元素顶部在容器内容中的位置（相对内容顶部，含当前 scrollTop），用于计算滚动目标 */
export function offsetWithin(container: HTMLElement, el: HTMLElement): number {
  return el.getBoundingClientRect().top - container.getBoundingClientRect().top + container.scrollTop
}

/** 把容器滚动到元素处，元素顶部与容器上边缘保留 HEADING_GAP */
export function scrollToElement(container: HTMLElement, el: HTMLElement): void {
  scrollContainerTo(container, offsetWithin(container, el) - HEADING_GAP)
}

/** requestAnimationFrame 节流：同一帧内多次 run 只执行一次 fn；cancel 取消尚未执行的一次 */
export function rafThrottle(fn: () => void): { run: () => void; cancel: () => void } {
  let pending = false
  let handle = 0
  return {
    run: () => {
      if (pending) return
      pending = true
      // 先置 pending 再登记：回调同步执行（测试桩）时也能正确复位
      handle = window.requestAnimationFrame(() => {
        pending = false
        fn()
      })
    },
    cancel: () => {
      if (pending) window.cancelAnimationFrame(handle)
      pending = false
    },
  }
}

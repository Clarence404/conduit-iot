/**
 * 页内滚动测试的几何桩（jsdom 不做布局）：滚动区（[data-test="scroll-area"]）顶部在 0、高 600；
 * 区内第 i 个 h2 / h3（按文档顺序）在内容中的顶部为 (i + 1) × 100，屏幕位置随滚动区 scrollTop 变化。
 * scrollTop 改为可读写；Element.scrollTo 记下调用（容器与目标位置）、设置 scrollTop 并派发 scroll 事件；
 * requestAnimationFrame 同步执行。用完调用 restore。
 */
import { vi } from 'vitest'
import { HEADING_GAP } from '@/utils/scrollContainer'

const AREA = '[data-test="scroll-area"]'

/** 标题在其滚动区内容中的顶部位置；不是滚动区内带 id 的 h2 / h3 时为 null */
function headingTop(el: Element): number | null {
  if (!/^H[23]$/.test(el.tagName) || !el.id) return null
  const area = el.closest(AREA)
  if (!area) return null
  return (Array.from(area.querySelectorAll('h2[id], h3[id]')).indexOf(el) + 1) * 100
}

function rect(top: number, height: number): DOMRect {
  return { top, bottom: top + height, left: 0, right: 0, width: 0, height, x: 0, y: top, toJSON: () => ({}) } as DOMRect
}

/** 一次 scrollTo 调用 */
export interface ScrollCall {
  container: HTMLElement
  top: number
}

/** 安装几何桩 */
export function stubScrollGeometry() {
  const originalRect = Element.prototype.getBoundingClientRect
  const originalScrollTo = Element.prototype.scrollTo
  const originalScrollTop = Object.getOwnPropertyDescriptor(Element.prototype, 'scrollTop')
  const positions = new WeakMap<Element, number>()
  const calls: ScrollCall[] = []

  Object.defineProperty(Element.prototype, 'scrollTop', {
    configurable: true,
    get(this: Element) {
      return positions.get(this) ?? 0
    },
    set(this: Element, value: number) {
      positions.set(this, value)
    },
  })
  Element.prototype.getBoundingClientRect = function (this: Element) {
    const top = headingTop(this)
    if (top !== null) return rect(top - (this.closest(AREA) as HTMLElement).scrollTop, 30)
    if (this.matches(AREA)) return rect(0, 600)
    return originalRect.call(this)
  }
  Element.prototype.scrollTo = vi.fn(function (this: HTMLElement, options?: ScrollToOptions | number) {
    const top = typeof options === 'object' ? (options.top ?? 0) : 0
    calls.push({ container: this, top })
    this.scrollTop = top
    this.dispatchEvent(new Event('scroll'))
  }) as typeof Element.prototype.scrollTo
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
    cb(0)
    return 1
  })
  vi.stubGlobal('cancelAnimationFrame', () => undefined)

  return {
    calls,
    /** 把滚动区滚到指定位置（模拟用户滚动：设置 scrollTop 并派发 scroll） */
    scroll(container: Element, top: number) {
      container.scrollTop = top
      container.dispatchEvent(new Event('scroll'))
    },
    /** 某次滚动的目标标题 id（目标位置 = 标题顶部 − HEADING_GAP） */
    headingId(call: ScrollCall | undefined): string | undefined {
      if (!call) return undefined
      return Array.from(call.container.querySelectorAll<HTMLElement>('h2[id], h3[id]')).find((h) => headingTop(h) === call.top + HEADING_GAP)?.id
    },
    restore() {
      Element.prototype.getBoundingClientRect = originalRect
      Element.prototype.scrollTo = originalScrollTo
      if (originalScrollTop) Object.defineProperty(Element.prototype, 'scrollTop', originalScrollTop)
      else delete (Element.prototype as { scrollTop?: number }).scrollTop
      vi.unstubAllGlobals()
    },
  }
}

/**
 * GridEditor 组件测试（V0.6-A spec 5.6）：拖标题栏移动、拖右下角缩放，按单元格吸附；松手时与其他组件重叠则退回原位并提示；
 * 缩放限制在 w 2～24、h 2～24、x + w ≤ 24。网格宽度经 getBoundingClientRect 取得，测试中固定为每列 40 px（含 8 px 间距）。
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import ElementPlus, { ElMessage } from 'element-plus'
import GridEditor from './GridEditor.vue'
import type { DashboardWidget } from '@/api/dashboards'

const WIDGETS: DashboardWidget[] = [
  { id: 'a', type: 'TEXT', title: 'A', x: 0, y: 0, w: 6, h: 4, config: { text: 'A' } },
  { id: 'b', type: 'TEXT', title: 'B', x: 6, y: 0, w: 6, h: 4, config: { text: 'B' } },
]

/** 24 列 × 40 px 间距 8 px：网格宽 24 × 40 − 8 */
const GRID_WIDTH = 24 * 40 - 8

const mounted: VueWrapper[] = []

function mountEditor(widgets = WIDGETS) {
  const wrapper = mount(GridEditor, {
    props: { widgets },
    slots: { default: '<template #default="{ widget }"><span class="inner">{{ widget.id }}</span></template>' },
    global: { plugins: [ElementPlus] },
    attachTo: document.body,
  })
  mounted.push(wrapper)
  const grid = wrapper.find('[data-test="editor-grid"]').element as HTMLElement
  vi.spyOn(grid, 'getBoundingClientRect').mockReturnValue({ width: GRID_WIDTH, height: 800, top: 0, left: 0, right: GRID_WIDTH, bottom: 800, x: 0, y: 0, toJSON: () => ({}) })
  return wrapper
}

function cell(wrapper: VueWrapper, id: string) {
  return wrapper.find(`[data-test="editor-cell"][data-id="${id}"]`)
}

/** 在 handle 上按下，在 window 上移动与松开（拖动期间的监听挂在 window 上） */
async function drag(wrapper: VueWrapper, id: string, handle: 'drag-handle' | 'resize-handle', dx: number, dy: number) {
  await cell(wrapper, id).find(`[data-test="${handle}"]`).trigger('pointerdown', { clientX: 100, clientY: 100, button: 0 })
  window.dispatchEvent(new MouseEvent('pointermove', { clientX: 100 + dx, clientY: 100 + dy }))
  await wrapper.vm.$nextTick()
  window.dispatchEvent(new MouseEvent('pointerup', { clientX: 100 + dx, clientY: 100 + dy }))
  await wrapper.vm.$nextTick()
}

function lastEmitted(wrapper: VueWrapper): DashboardWidget[] {
  const events = wrapper.emitted('update:widgets') as DashboardWidget[][][]
  return events[events.length - 1][0]
}

describe('GridEditor', () => {
  beforeEach(() => {
    vi.spyOn(ElMessage, 'warning').mockReturnValue(undefined as never)
  })

  afterEach(() => {
    mounted.splice(0).forEach((w) => w.unmount())
    vi.restoreAllMocks()
  })

  it('dragSnapsToCells', async () => {
    const wrapper = mountEditor()
    // 向下 1.6 格、向右 0.4 格：吸附为 (0, 2)
    await drag(wrapper, 'a', 'drag-handle', 17, 63)
    expect(lastEmitted(wrapper).find((w) => w.id === 'a')).toMatchObject({ x: 0, y: 2, w: 6, h: 4 })
    // 拖动中按吸附后的位置预览
    await cell(wrapper, 'b').find('[data-test="drag-handle"]').trigger('pointerdown', { clientX: 0, clientY: 0, button: 0 })
    window.dispatchEvent(new MouseEvent('pointermove', { clientX: 81, clientY: 175 }))
    await wrapper.vm.$nextTick()
    expect(cell(wrapper, 'b').attributes('style')).toContain('grid-column: 9 / span 6')
    expect(cell(wrapper, 'b').attributes('style')).toContain('grid-row: 5 / span 4')
    window.dispatchEvent(new MouseEvent('pointerup', { clientX: 81, clientY: 175 }))
    await wrapper.vm.$nextTick()
    expect(lastEmitted(wrapper).find((w) => w.id === 'b')).toMatchObject({ x: 8, y: 4 })
  })

  it('overlapRevertsWithMessage', async () => {
    const wrapper = mountEditor()
    await drag(wrapper, 'a', 'drag-handle', 4 * 40, 0)
    expect(wrapper.emitted('update:widgets')).toBeUndefined()
    expect(ElMessage.warning).toHaveBeenCalledWith('与其他组件重叠，已退回原位')
    expect(cell(wrapper, 'a').attributes('style')).toContain('grid-column: 1 / span 6')
  })

  it('resizeClampedToBounds', async () => {
    const wrapper = mountEditor([{ ...WIDGETS[1], x: 10, y: 0 }])
    // 往右拖 40 格：w 截到 24 − x = 14；往下拖 40 格：h 截到 24
    await drag(wrapper, 'b', 'resize-handle', 40 * 40, 40 * 40)
    expect(lastEmitted(wrapper)[0]).toMatchObject({ x: 10, w: 14, h: 24 })
    await wrapper.setProps({ widgets: lastEmitted(wrapper) })
    // 往左上拖很多：w、h 都不小于 2
    await drag(wrapper, 'b', 'resize-handle', -40 * 40, -40 * 40)
    expect(lastEmitted(wrapper)[0]).toMatchObject({ x: 10, w: 2, h: 2 })
  })

  it('emits configure and remove from the cell toolbar', async () => {
    const wrapper = mountEditor()
    await cell(wrapper, 'a').find('[data-test="widget-configure"]').trigger('click')
    await cell(wrapper, 'b').find('[data-test="widget-remove"]').trigger('click')
    expect(wrapper.emitted('configure')).toEqual([['a']])
    expect(wrapper.emitted('remove')).toEqual([['b']])
  })
})

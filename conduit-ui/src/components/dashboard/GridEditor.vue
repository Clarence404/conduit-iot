<script setup lang="ts">
/**
 * 仪表盘网格编辑器（V0.6-A spec 5.6）：与查看页同一套 24 列 CSS Grid（行高 32 px、间距 8 px），不引入第三方网格库。
 * - 拖组件顶部的标题栏移动、拖右下角缩放，按单元格吸附（pointer 事件，拖动期间监听挂在 window 上）；拖动中按吸附后的位置预览，
 *   与其他组件重叠时预览标红；
 * - 移动时位置限制在网格内，缩放时 w 2～24、h 2～24、x + w ≤ 24；松手时若与其他组件重叠，退回原位并提示（不自动挤开别的组件）；
 * - 标题栏上的「配置」「删除」发出 configure / remove，由页面打开配置抽屉或确认删除；
 * - errorId 指向的组件（保存时布局校验出错的那个）同样标红；
 * - 位置变化经 update:widgets 发出新数组，不修改传入的数组。
 */
import { computed, onBeforeUnmount, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Delete, Setting } from '@element-plus/icons-vue'
import type { DashboardWidget } from '@/api/dashboards'
import { useI18n } from 'vue-i18n'
import { GRID_COLUMNS, MAX_H, MAX_Y, MIN_SIZE, ROW_HEIGHT, widgetTypeLabel, moveWidget, overlaps, resizeWidget, snap } from '@/utils/dashboardLayout'

const props = withDefaults(
  defineProps<{
    widgets: DashboardWidget[]
    /** 保存时服务端或前端校验指出有错误的组件 id：用与重叠预览相同的红框标出 */
    errorId?: string | null
  }>(),
  { errorId: null },
)
const { t } = useI18n()
const emit = defineEmits<{ 'update:widgets': [widgets: DashboardWidget[]]; configure: [id: string]; remove: [id: string] }>()
defineSlots<{ default(props: { widget: DashboardWidget }): unknown }>()

/** 网格间距（px），与查看页 DashboardGrid 的 --cd-space-2 一致 */
const GAP = 8

type Box = Pick<DashboardWidget, 'x' | 'y' | 'w' | 'h'>
/** 进行中的拖动：起点指针坐标、组件原位置与吸附后的预览位置 */
interface Drag {
  id: string
  mode: 'move' | 'resize'
  startX: number
  startY: number
  origin: Box
  preview: Box
}

const gridEl = ref<HTMLElement | null>(null)
const drag = ref<Drag | null>(null)

/** 一个单元格的步长（px）：列宽 + 间距、行高 + 间距 */
function pitch(): { col: number; row: number } {
  const width = gridEl.value?.getBoundingClientRect().width ?? 0
  return { col: (width + GAP) / GRID_COLUMNS, row: ROW_HEIGHT + GAP }
}

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v))
}

/** 组件当前显示的位置：拖动中的那个用预览位置 */
function boxOf(w: DashboardWidget): Box {
  return drag.value?.id === w.id ? drag.value.preview : w
}

function cellStyle(w: DashboardWidget): Record<string, string> {
  const b = boxOf(w)
  return { gridColumn: `${b.x + 1} / span ${b.w}`, gridRow: `${b.y + 1} / span ${b.h}` }
}

/** 预览位置是否与其他组件重叠（预览标红） */
const previewConflict = computed(() => {
  const d = drag.value
  if (!d) return false
  return props.widgets.some((w) => w.id !== d.id && overlaps(w, d.preview))
})

/** 指针按下：只响应主键，记下起点并开始监听 window 上的移动与松开 */
function onPointerDown(e: PointerEvent, w: DashboardWidget, mode: Drag['mode']) {
  if (e.button !== undefined && e.button !== 0) return
  e.preventDefault()
  const origin = { x: w.x, y: w.y, w: w.w, h: w.h }
  drag.value = { id: w.id, mode, startX: e.clientX, startY: e.clientY, origin, preview: { ...origin } }
  window.addEventListener('pointermove', onPointerMove)
  window.addEventListener('pointerup', onPointerUp)
  window.addEventListener('pointercancel', cancel)
}

/** 指针移动：按单元格吸附并限制在网格内，更新预览 */
function onPointerMove(e: PointerEvent) {
  const d = drag.value
  if (!d) return
  const { col, row } = pitch()
  const dx = snap(e.clientX - d.startX, col)
  const dy = snap(e.clientY - d.startY, row)
  const o = d.origin
  d.preview =
    d.mode === 'move'
      ? { ...o, x: clamp(o.x + dx, 0, GRID_COLUMNS - o.w), y: clamp(o.y + dy, 0, MAX_Y) }
      : { ...o, w: clamp(o.w + dx, MIN_SIZE, GRID_COLUMNS - o.x), h: clamp(o.h + dy, MIN_SIZE, MAX_H) }
}

function detach() {
  window.removeEventListener('pointermove', onPointerMove)
  window.removeEventListener('pointerup', onPointerUp)
  window.removeEventListener('pointercancel', cancel)
}

/** 取消拖动（pointercancel、卸载）：退回原位，不发出变化 */
function cancel() {
  detach()
  drag.value = null
}

/** 松手：位置没变不发出；与其他组件重叠退回原位并提示，否则发出新布局 */
function onPointerUp(e: PointerEvent) {
  onPointerMove(e)
  const d = drag.value
  detach()
  drag.value = null
  if (!d) return
  const { origin: o, preview: p } = d
  if (o.x === p.x && o.y === p.y && o.w === p.w && o.h === p.h) return
  const next = d.mode === 'move' ? moveWidget(props.widgets, d.id, p.x, p.y) : resizeWidget(props.widgets, d.id, p.w, p.h)
  if (!next) {
    ElMessage.warning(t('dashboard.grid.overlap'))
    return
  }
  emit('update:widgets', next)
}

onBeforeUnmount(cancel)
</script>

<template>
  <div
    ref="gridEl"
    class="editor-grid"
    data-test="editor-grid"
    :style="{ gridTemplateColumns: `repeat(${GRID_COLUMNS}, minmax(0, 1fr))`, gridAutoRows: `${ROW_HEIGHT}px`, gap: `${GAP}px` }"
  >
    <div
      v-for="w in widgets"
      :key="w.id"
      class="cell"
      :class="{ dragging: drag?.id === w.id, conflict: (drag?.id === w.id && previewConflict) || w.id === errorId }"
      data-test="editor-cell"
      :data-id="w.id"
      :style="cellStyle(w)"
    >
      <div class="bar" data-test="drag-handle" :title="$t('dashboard.grid.dragMove')" @pointerdown="onPointerDown($event, w, 'move')">
        <span class="bar-title">{{ w.title || widgetTypeLabel(w.type) }}</span>
        <el-button data-test="widget-configure" link size="small" :icon="Setting" :title="$t('dashboard.grid.configure')" @pointerdown.stop @click="emit('configure', w.id)" />
        <el-button data-test="widget-remove" link size="small" type="danger" :icon="Delete" :title="$t('common.delete')" @pointerdown.stop @click="emit('remove', w.id)" />
      </div>
      <div class="content">
        <slot :widget="w" />
      </div>
      <div class="resize" data-test="resize-handle" :title="$t('dashboard.grid.resize')" @pointerdown="onPointerDown($event, w, 'resize')" />
    </div>
  </div>
</template>

<style scoped>
.editor-grid {
  display: grid;
  min-height: 320px;
  padding: 4px;
  border: 1px dashed var(--el-border-color);
  border-radius: var(--cd-radius);
  background-color: var(--el-fill-color-lighter);
}
.cell {
  position: relative;
  display: flex;
  flex-direction: column;
  min-width: 0;
  min-height: 0;
  outline: 1px dashed var(--el-color-primary-light-5);
  border-radius: var(--cd-radius);
}
.cell.dragging {
  z-index: 2;
  opacity: 0.85;
  outline: 2px solid var(--el-color-primary);
}
.cell.conflict {
  outline-color: var(--el-color-danger);
}
.bar {
  flex: none;
  display: flex;
  align-items: center;
  gap: 2px;
  height: 22px;
  padding: 0 var(--cd-space-2);
  cursor: move;
  touch-action: none;
  user-select: none;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  background: var(--el-fill-color);
  border-radius: var(--cd-radius) var(--cd-radius) 0 0;
}
.bar-title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.content {
  flex: 1;
  min-height: 0;
}
.resize {
  position: absolute;
  right: 0;
  bottom: 0;
  width: 14px;
  height: 14px;
  cursor: nwse-resize;
  touch-action: none;
  border-right: 3px solid var(--el-color-primary);
  border-bottom: 3px solid var(--el-color-primary);
  border-bottom-right-radius: var(--cd-radius);
}
</style>

<script setup lang="ts">
/**
 * 仪表盘网格（V0.6-A spec 5.2、5.6）：24 列 CSS Grid、行高 32 px，按组件的 x / y / w / h 摆放（grid-column / grid-row 从 1 起）。
 * 查看页只渲染、不带拖动（拖动与缩放在编辑器中）。每个组件的内容由默认插槽按 widget 渲染。
 */
import type { DashboardWidget } from '@/api/dashboards'
import { GRID_COLUMNS, ROW_HEIGHT } from '@/utils/dashboardLayout'

defineProps<{ widgets: DashboardWidget[] }>()
defineSlots<{ default(props: { widget: DashboardWidget }): unknown }>()

/** 组件在网格中的位置 */
function cellStyle(w: DashboardWidget): Record<string, string> {
  return { gridColumn: `${w.x + 1} / span ${w.w}`, gridRow: `${w.y + 1} / span ${w.h}` }
}
</script>

<template>
  <div class="dashboard-grid" :style="{ gridTemplateColumns: `repeat(${GRID_COLUMNS}, minmax(0, 1fr))`, gridAutoRows: `${ROW_HEIGHT}px` }">
    <div v-for="w in widgets" :key="w.id" class="cell" data-test="widget-cell" :style="cellStyle(w)">
      <slot :widget="w" />
    </div>
  </div>
</template>

<style scoped>
.dashboard-grid {
  display: grid;
  gap: var(--cd-space-2);
}
.cell {
  min-width: 0;
  min-height: 0;
}
</style>

/**
 * ECharts 按需引入：只注册历史曲线用到的折线图、网格、提示框、工具栏（框选缩放）、区域缩放、标记区域组件和 Canvas 渲染器，
 * 以及仪表盘组件（V0.6-A）用到的仪表盘图、柱状图、饼图（设备状态环形图）与图例；不引入 vue-echarts。组件测试中整体 mock 本模块。
 */
import * as echarts from 'echarts/core'
import { BarChart, GaugeChart, LineChart, PieChart } from 'echarts/charts'
import {
  DataZoomComponent,
  GridComponent,
  LegendComponent,
  MarkAreaComponent,
  ToolboxComponent,
  TooltipComponent,
} from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'

echarts.use([
  LineChart,
  GaugeChart,
  BarChart,
  PieChart,
  LegendComponent,
  GridComponent,
  TooltipComponent,
  ToolboxComponent,
  DataZoomComponent,
  MarkAreaComponent,
  CanvasRenderer,
])

/** 一个图表实例 */
export type ECharts = echarts.EChartsType

export { echarts }

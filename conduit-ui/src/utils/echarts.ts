/**
 * ECharts 按需引入：只注册历史曲线用到的折线图、网格、提示框、工具栏（框选缩放）、区域缩放、标记区域组件和 Canvas 渲染器，
 * 以及仪表盘组件（V0.6-A）用到的仪表盘图、柱状图、饼图（设备状态环形图）与图例；不引入 vue-echarts。组件测试中整体 mock 本模块。
 * 图表语言用 echarts/core 内置的 ZH / EN（工具栏提示等），由 chartLocale() 按当前界面语言给出，创建实例时传入。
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
import { currentLocale } from '@/i18n'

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

/** 当前界面语言对应的 ECharts 内置语言（echarts.init 的 locale 选项）；语言变化后须重建实例才生效 */
export function chartLocale(): 'ZH' | 'EN' {
  return currentLocale() === 'en' ? 'EN' : 'ZH'
}

<script setup lang="ts">
/**
 * 仪表盘组件内的 ECharts 容器（V0.6-A spec 5.6）：option 变化时整体重绘（notMerge），主题或语言切换时按新主题、新语言重建实例，
 * 容器尺寸变化（ResizeObserver，不支持时退回窗口 resize）时自适应，卸载时销毁。组件测试中整体 mock utils/echarts，
 * 断言交给本组件的 option。
 */
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { EChartsCoreOption } from 'echarts/core'
import { chartLocale, echarts, type ECharts } from '@/utils/echarts'
import { chartTheme, useTheme } from '@/composables/useTheme'
import { useLocaleRef } from '@/i18n'

const props = defineProps<{ option: EChartsCoreOption }>()

const el = ref<HTMLElement | null>(null)
const { isDark } = useTheme()
const locale = useLocaleRef()
let chart: ECharts | null = null
let observer: ResizeObserver | null = null

/** 按当前 option 绘制；实例不存在时按当前主题与语言创建 */
function render() {
  if (!el.value) return
  chart ??= echarts.init(el.value, chartTheme(isDark.value), { locale: chartLocale() })
  chart.setOption({ backgroundColor: 'transparent', ...props.option }, true)
}

function dispose() {
  chart?.dispose()
  chart = null
}

function resize() {
  chart?.resize()
}

watch(() => props.option, render)
watch([isDark, locale], () => {
  dispose()
  render()
})

onMounted(() => {
  render()
  if (typeof ResizeObserver !== 'undefined' && el.value) {
    observer = new ResizeObserver(resize)
    observer.observe(el.value)
  } else {
    window.addEventListener('resize', resize)
  }
})
onBeforeUnmount(() => {
  observer?.disconnect()
  window.removeEventListener('resize', resize)
  dispose()
})
</script>

<template>
  <div ref="el" class="widget-chart" />
</template>

<style scoped>
.widget-chart {
  width: 100%;
  height: 100%;
  min-height: 0;
}
</style>

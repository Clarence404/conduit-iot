<script setup lang="ts">
/**
 * 单值组件 VALUE（V0.6-A spec 5.3）：大号数字 + 单位 + 采样时间（卡片右上角）。unit / decimals 缺省取物模型；
 * 数值越过 warning / critical 分别用警告色 / 危险色（只对数值属性启用）；枚举 / 布尔显示文字；未上报「—」；
 * 设备查不到显示「无权查看或已删除」；取数失败「加载失败，重试」。
 */
import { computed } from 'vue'
import type { ValueConfig } from '@/api/dashboards'
import type { LatestEntry } from '@/composables/useDashboardData'
import { LEVEL_COLORS, noAccess, findValue, isNumeric, thresholdLevel, unitOf, valueText } from '@/utils/dashboardValue'
import WidgetCard from '../WidgetCard.vue'

const props = defineProps<{ title?: string; config: ValueConfig; latest?: LatestEntry }>()
const emit = defineEmits<{ retry: [] }>()

const v = computed(() => findValue(props.latest, props.config.property))
const text = computed(() => valueText(v.value, props.config))
const unit = computed(() => (v.value?.value === null || v.value?.enumLabel ? '' : unitOf(v.value, props.config)))
const level = computed(() => (isNumeric(v.value) ? thresholdLevel(v.value.value, props.config.thresholds) : 'normal'))
const name = computed(() => props.title || (typeof props.latest === 'object' ? `${props.latest.deviceName} · ${v.value?.name ?? props.config.property}` : props.config.property))
</script>

<template>
  <WidgetCard
    :title="name"
    :time="v?.ts ?? null"
    :loading="latest === undefined"
    :error="latest === 'error'"
    :message="latest === 'missing' ? noAccess() : null"
    @retry="emit('retry')"
  >
    <div class="value-box">
      <span class="value" data-test="value" :data-level="level" :style="{ color: LEVEL_COLORS[level] }">{{ text }}</span>
      <span v-if="unit && text !== '—'" class="unit">{{ unit }}</span>
    </div>
  </WidgetCard>
</template>

<style scoped>
.value-box {
  flex: 1;
  display: flex;
  align-items: baseline;
  justify-content: center;
  gap: var(--cd-space-1);
  align-self: stretch;
  padding-top: var(--cd-space-2);
}
.value {
  font-size: 36px;
  font-weight: 600;
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
}
.unit {
  font-size: 14px;
  color: var(--cd-text-muted);
}
</style>

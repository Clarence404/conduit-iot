<script setup lang="ts">
/**
 * 批量任务进度条：按占总数的比例把成功 / 失败 / 结果未知 / 跳过分色堆叠，剩余（待执行与执行中）为底色。
 * 颜色只用 Element Plus 的状态色变量；每段带 title 提示台数。showLegend 时在条下列出各状态台数。
 */
import { computed } from 'vue'
import type { BatchCounts } from '@/api/types'
import { finishedCount, progressSegments } from '@/utils/batchJob'

const props = withDefaults(defineProps<{ counts: BatchCounts; showLegend?: boolean }>(), { showLegend: false })

const segments = computed(() => progressSegments(props.counts))
const finished = computed(() => finishedCount(props.counts) + props.counts.skipped)
</script>

<template>
  <div class="batch-progress" data-test="batch-progress">
    <div class="bar" role="progressbar" :aria-valuenow="finished" :aria-valuemax="counts.total">
      <span
        v-for="s in segments"
        v-show="s.count > 0"
        :key="s.key"
        :data-test="`seg-${s.key}`"
        :class="['seg', s.key]"
        :style="{ width: `${s.percent}%` }"
        :title="$t('batch.progress.segmentTitle', { label: s.label, count: s.count })"
      />
    </div>
    <div v-if="showLegend" class="legend">
      <span v-for="s in segments" :key="s.key" class="legend-item">
        <i :class="['dot', s.key]" />{{ s.label }} {{ s.count }}
      </span>
      <span class="legend-item"><i class="dot rest" />{{ $t('batch.itemState.PENDING') }} {{ counts.pending }}</span>
      <span class="legend-item"><i class="dot running" />{{ $t('batch.itemState.RUNNING') }} {{ counts.running }}</span>
    </div>
    <div v-else class="summary cd-muted">{{ finished }} / {{ counts.total }}</div>
  </div>
</template>

<style scoped>
.batch-progress {
  min-width: 140px;
}
.bar {
  display: flex;
  height: 8px;
  overflow: hidden;
  border-radius: 4px;
  background: var(--el-fill-color);
}
.seg {
  height: 100%;
}
.succeeded,
.dot.succeeded {
  background: var(--el-color-success);
}
.failed,
.dot.failed {
  background: var(--el-color-danger);
}
.unknown,
.dot.unknown {
  background: var(--el-color-warning);
}
.skipped,
.dot.skipped {
  background: var(--el-color-info-light-3);
}
.dot.rest {
  background: var(--el-fill-color-dark);
}
.dot.running {
  background: var(--el-color-primary-light-5);
}
.summary {
  margin-top: 2px;
  font-size: 12px;
}
.legend {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 16px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  margin-right: 4px;
  border-radius: 50%;
}
</style>

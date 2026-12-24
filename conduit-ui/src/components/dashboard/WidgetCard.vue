<script setup lang="ts">
/**
 * 仪表盘组件卡片（V0.6-A spec 5.6）：标题、右上角数据时间、内容；加载中显示骨架，失败显示「加载失败，重试」（不显示 0，点击发出 retry），
 * 有 message 时（如「无权查看或已删除」「范围不存在或无权查看」）用提示代替内容。单个组件的状态只影响这一张卡片。
 */
import { formatDateTime } from '@/utils/format'

withDefaults(
  defineProps<{
    title?: string
    /** 数据时间（毫秒）；null 不显示 */
    time?: number | null
    loading?: boolean
    error?: boolean
    message?: string | null
  }>(),
  { title: '', time: null, loading: false, error: false, message: null },
)
const emit = defineEmits<{ retry: [] }>()
</script>

<template>
  <div class="widget-card">
    <div class="head">
      <span class="title" data-test="widget-title" :title="title">{{ title }}</span>
      <span v-if="time !== null && !error && !loading" class="time" data-test="widget-time">{{ formatDateTime(time) }}</span>
      <slot name="extra" />
    </div>
    <div class="body">
      <el-skeleton v-if="loading" :rows="2" animated />
      <div v-else-if="error" class="state">
        <el-button data-test="widget-retry" link type="primary" @click="emit('retry')">{{ $t('dashboard.loadFailedRetry') }}</el-button>
      </div>
      <div v-else-if="message" class="state muted" data-test="widget-message">{{ message }}</div>
      <slot v-else />
    </div>
  </div>
</template>

<style scoped>
.widget-card {
  display: flex;
  flex-direction: column;
  height: 100%;
  box-sizing: border-box;
  padding: var(--cd-space-2) var(--cd-space-3);
  background: var(--cd-panel-bg);
  border: 1px solid var(--cd-panel-border);
  border-radius: var(--cd-radius);
  box-shadow: var(--cd-shadow);
  overflow: hidden;
}
.head {
  display: flex;
  align-items: center;
  gap: var(--cd-space-2);
  min-height: 22px;
}
.title {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.time {
  flex: none;
  font-size: 12px;
  color: var(--cd-text-muted);
}
.body {
  flex: 1;
  min-height: 0;
  position: relative;
  display: flex;
  flex-direction: column;
}
.state {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
}
.muted {
  color: var(--cd-text-muted);
}
</style>

<script setup lang="ts">
/**
 * 文本组件 TEXT（V0.6-A spec 5.3）：纯文本按 white-space: pre-wrap 显示；一律文本插值，不渲染 HTML 或 Markdown（不用 v-html）。
 */
import type { TextConfig } from '@/api/dashboards'
import WidgetCard from '../WidgetCard.vue'

defineProps<{ title?: string; config: TextConfig }>()
</script>

<template>
  <WidgetCard :title="title">
    <div class="text" data-test="text">{{ config.text }}</div>
  </WidgetCard>
</template>

<style scoped>
.text {
  flex: 1;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--el-text-color-regular);
  line-height: 1.6;
}
</style>

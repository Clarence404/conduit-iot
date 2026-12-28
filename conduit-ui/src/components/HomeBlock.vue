<script setup lang="ts">
/** 首页的一块卡片：标题、右上角链接、加载中骨架与「加载失败，重试」。 */
import type { RouteLocationRaw } from 'vue-router'

defineProps<{ title: string; link?: RouteLocationRaw; linkText?: string; loading?: boolean; failed?: boolean }>()
defineEmits<{ retry: [] }>()
</script>

<template>
  <section class="home-block cd-panel">
    <header class="home-block__head">
      <h2>{{ title }}</h2>
      <router-link v-if="link" :to="link">{{ linkText }}</router-link>
    </header>
    <div v-if="failed" class="cd-muted home-block__failed" data-test="failed">
      {{ $t('home.loadFailed') }}
      <el-button link type="primary" @click="$emit('retry')">{{ $t('common.retry') }}</el-button>
    </div>
    <el-skeleton v-else-if="loading" :rows="3" animated />
    <slot v-else />
  </section>
</template>

<style scoped>
.home-block {
  min-width: 0;
}
.home-block__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  margin-bottom: var(--cd-space-2);
}
.home-block__head h2 {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}
.home-block__head a {
  color: var(--el-color-primary);
  font-size: 13px;
  text-decoration: none;
}
.home-block__failed {
  padding: var(--cd-space-4) 0;
}
</style>

<script setup lang="ts">
/**
 * 接入中心标签内容的页内滚动区：占满父元素高度，只有本区域纵向滚动（外层页面头与标签栏保持不动）。
 * 滚动超过 150 像素后在右下角显示「回到顶部」按钮（按钮在滚动区之外的定位层上，不随内容滚走），点击把本区域平滑滚回顶部。
 * 滚动事件以 requestAnimationFrame 节流后发出 scroll（参数为滚动容器），供文档目录高亮当前章节；scroller 经 defineExpose 暴露。
 */
import { onBeforeUnmount, ref } from 'vue'
import { Top } from '@element-plus/icons-vue'
import { rafThrottle, scrollContainerTo } from '@/utils/scrollContainer'

const emit = defineEmits<{
  scroll: [container: HTMLElement]
}>()

/** 显示「回到顶部」的滚动距离（像素） */
const BACK_TO_TOP_AFTER = 150

/** 滚动容器 */
const scroller = ref<HTMLElement | null>(null)
/** 是否显示「回到顶部」 */
const showTop = ref(false)

/** 节流后的滚动处理：更新按钮显示并发出 scroll */
const onScroll = rafThrottle(() => {
  const el = scroller.value
  if (!el) return
  showTop.value = el.scrollTop > BACK_TO_TOP_AFTER
  emit('scroll', el)
})

/** 回到顶部（只滚动本区域） */
function toTop(): void {
  if (scroller.value) scrollContainerTo(scroller.value, 0)
}

onBeforeUnmount(onScroll.cancel)

defineExpose({ scroller })
</script>

<template>
  <div class="scroll-area">
    <div ref="scroller" class="scroll-body" data-test="scroll-area" @scroll.passive="onScroll.run">
      <slot />
    </div>
    <el-button
      v-show="showTop"
      class="back-to-top"
      data-test="back-to-top"
      circle
      :icon="Top"
      :title="$t('access.backToTop')"
      :aria-label="$t('access.backToTop')"
      @click="toTop"
    />
  </div>
</template>

<style scoped>
.scroll-area {
  position: relative;
  height: 100%;
  min-height: 0;
}
.scroll-body {
  height: 100%;
  overflow-y: auto;
  overscroll-behavior: contain;
}
.back-to-top {
  position: absolute;
  right: var(--cd-space-4);
  bottom: var(--cd-space-4);
  z-index: 2;
  box-shadow: var(--el-box-shadow-light);
}
</style>

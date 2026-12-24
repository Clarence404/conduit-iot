<script setup lang="ts">
/**
 * 外观设置面板（顶栏「外观」按钮弹出）：主题 浅色 / 深色 / 跟随系统，侧栏 浅色 / 深色。
 * 选择即时生效（主题由 useTheme 监听 store 应用）并写入外观偏好。两组单选都带 aria-label，并用 aria-labelledby 关联可见的「主题」「侧栏」标签。
 */
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { useUiStore, type SidebarStyle, type ThemePref } from '@/stores/ui'

const ui = useUiStore()
const { t } = useI18n()

/** 主题选项（computed：随界面语言变化） */
const THEMES = computed<{ value: ThemePref; label: string }[]>(() => [
  { value: 'light', label: t('appearance.light') },
  { value: 'dark', label: t('appearance.dark') },
  { value: 'system', label: t('appearance.system') },
])
/** 侧栏风格选项 */
const SIDEBAR_STYLES = computed<{ value: SidebarStyle; label: string }[]>(() => [
  { value: 'light', label: t('appearance.light') },
  { value: 'dark', label: t('appearance.dark') },
])

/** 主题单选变化 */
function onTheme(value: unknown) {
  ui.setTheme(value as ThemePref)
}

/** 侧栏风格单选变化 */
function onSidebarStyle(value: unknown) {
  ui.setSidebarStyle(value as SidebarStyle)
}
</script>

<template>
  <div class="appearance">
    <div class="group">
      <div id="appearance-theme-label" class="label">{{ t('appearance.theme') }}</div>
      <el-radio-group :model-value="ui.theme" size="small" :aria-label="t('appearance.theme')" aria-labelledby="appearance-theme-label" @change="onTheme">
        <el-radio-button v-for="o in THEMES" :key="o.value" :value="o.value">{{ o.label }}</el-radio-button>
      </el-radio-group>
    </div>
    <div class="group">
      <div id="appearance-sidebar-label" class="label">{{ t('appearance.sidebar') }}</div>
      <el-radio-group :model-value="ui.sidebarStyle" size="small" :aria-label="t('appearance.sidebarStyle')" aria-labelledby="appearance-sidebar-label" @change="onSidebarStyle">
        <el-radio-button v-for="s in SIDEBAR_STYLES" :key="s.value" :value="s.value">{{ s.label }}</el-radio-button>
      </el-radio-group>
    </div>
  </div>
</template>

<style scoped>
.appearance {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-3);
}
.label {
  margin-bottom: var(--cd-space-1);
  color: var(--cd-text-muted);
  font-size: 12px;
}
</style>

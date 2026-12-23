<script setup lang="ts">
/**
 * 语言菜单：地球图标按钮，点击弹出语言下拉（选项来自 LANGUAGE_OPTIONS，名称用各语言自称，当前语言打勾）。
 * 选择即切换并（已登录时）保存到账号，见 useLanguageSwitch。用于顶栏「外观设置」旁与登录页右上角。
 */
import { Check } from '@element-plus/icons-vue'
import { LANGUAGE_OPTIONS } from '@/i18n/languages'
import { isAppLocale } from '@/i18n'
import { useLanguageSwitch } from '@/composables/useLanguageSwitch'

const { locale, switchTo } = useLanguageSwitch()

/** 下拉命令：语言代码 */
function onCommand(command: unknown) {
  if (isAppLocale(command)) void switchTo(command)
}
</script>

<template>
  <el-dropdown trigger="click" @command="onCommand">
    <el-button circle data-test="language-trigger" :title="$t('language.menu')" :aria-label="$t('language.menu')">
      <svg class="globe" viewBox="0 0 24 24" aria-hidden="true">
        <circle cx="12" cy="12" r="9" />
        <path d="M3 12h18M12 3c2.5 2.6 3.8 5.6 3.8 9s-1.3 6.4-3.8 9c-2.5-2.6-3.8-5.6-3.8-9S9.5 5.6 12 3z" />
      </svg>
    </el-button>
    <template #dropdown>
      <el-dropdown-menu>
        <el-dropdown-item v-for="o in LANGUAGE_OPTIONS" :key="o.value" :command="o.value" data-test="language-option">
          <span class="option">
            <span>{{ o.label }}</span>
            <el-icon v-if="o.value === locale" class="check"><Check /></el-icon>
          </span>
        </el-dropdown-item>
      </el-dropdown-menu>
    </template>
  </el-dropdown>
</template>

<style scoped>
.globe {
  width: 16px;
  height: 16px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.6;
}
.option {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  min-width: 88px;
}
.check {
  color: var(--el-color-primary);
}
</style>

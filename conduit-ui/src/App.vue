<script setup lang="ts">
/**
 * 应用根组件：在 el-config-provider 中渲染路由出口（Element Plus 组件的内置文字跟随当前界面语言），
 * 并让浏览器标签标题跟随当前页面（「页面名或对象名称 · Conduit」）。
 */
import { watchEffect } from 'vue'
import { useCurrentPage } from '@/composables/useBreadcrumb'
import { elementLocale } from '@/i18n'

const { title } = useCurrentPage()

watchEffect(() => {
  document.title = title.value
})
</script>

<template>
  <el-config-provider :locale="elementLocale">
    <router-view />
  </el-config-provider>
</template>

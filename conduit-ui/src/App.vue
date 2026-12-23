<script setup lang="ts">
/**
 * 应用根组件：在 el-config-provider 中渲染路由出口（Element Plus 组件的内置文字跟随当前界面语言）。
 * 浏览器标签标题由 router/index.ts 按当前路由、对象名称与界面语言维护。
 */
import { elementLocale } from '@/i18n'
</script>

<template>
  <el-config-provider :locale="elementLocale">
    <router-view />
  </el-config-provider>
</template>

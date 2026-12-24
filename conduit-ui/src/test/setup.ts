/**
 * Vitest 全局初始化：给全部组件挂载安装 i18n 插件，并在每个用例开始前把语言固定为中文（不写本机偏好），
 * 让现有断言照旧按中文运行；需要英文的用例自行调用 setLocale('en', { persist: false })。
 */
import { beforeEach } from 'vitest'
import { config } from '@vue/test-utils'
import { i18n, setLocale } from '@/i18n'

config.global.plugins.push(i18n)

beforeEach(() => {
  setLocale('zh-CN', { persist: false })
})

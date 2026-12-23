/**
 * 把界面国际化安装到应用：安装 vue-i18n 插件，并以应用级全局配置提供 Element Plus 语言包（响应式，跟随 setLocale）。
 * 为什么要应用级：编程式的 ElMessageBox / ElMessage 用应用上下文渲染，不在 App.vue 的 el-config-provider 之内，
 * 只有 app 级 provide 的语言包才能让它们的内置按钮文字（确定 / 取消）随界面语言切换。
 * 单独成文件是为了不让测试全局 setup（只需 i18n/index）引入整个 element-plus。
 */
import { computed, type App } from 'vue'
import { provideGlobalConfig } from 'element-plus'
import { elementLocale, i18n } from './index'

/** 安装 vue-i18n，并在应用级提供随当前语言变化的 Element Plus 语言包 */
export function installI18n(app: App): void {
  app.use(i18n)
  provideGlobalConfig(computed(() => ({ locale: elementLocale.value })), app, true)
}

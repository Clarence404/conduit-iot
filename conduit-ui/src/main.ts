/**
 * 前端入口：创建应用并安装 Pinia、路由、vue-i18n 与 Element Plus；引入 Element Plus 暗色变量与应用设计变量，
 * 并在挂载前按本机偏好应用主题与界面语言（避免首屏闪烁）。Element Plus 的语言包由 installI18n 在应用级、
 * App.vue 的 el-config-provider 在组件树内按当前语言提供（编程式消息框只认应用级）。
 */

import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import 'element-plus/theme-chalk/dark/css-vars.css'
import './styles/tokens.css'
import App from './App.vue'
import router from './router'
import { useUiStore } from './stores/ui'
import { installTheme } from './composables/useTheme'
import { initLocale } from './i18n'
import { installI18n } from './i18n/install'

const pinia = createPinia()
const app = createApp(App).use(pinia)
const ui = useUiStore(pinia)
installTheme(() => ui.theme)
initLocale()
app.use(ElementPlus)
installI18n(app)
app.use(router).mount('#app')

/**
 * 懒加载页面失败的兜底提示（国际化 A）：发版后旧页面再去取已不存在的 chunk、或网络中断时，
 * vue-router 的导航以动态导入错误失败，界面原本没有任何反馈。这里识别这类错误并按当前语言提示刷新页面。
 */
import { ElMessage } from 'element-plus'
import { t } from '@/i18n'

/** 各浏览器与 Vite 对「动态导入 / 预加载失败」的报错特征 */
const CHUNK_ERROR_PATTERNS = [
  /Failed to fetch dynamically imported module/i,
  /error loading dynamically imported module/i,
  /Importing a module script failed/i,
  /Unable to preload CSS/i,
  /Loading (CSS )?chunk .* failed/i,
]

/**
 * 是否为懒加载 chunk 失败。
 * @param error 路由导航抛出的错误（任意值）
 */
export function isChunkLoadError(error: unknown): boolean {
  if (!(error instanceof Error)) return false
  if (error.name === 'ChunkLoadError') return true
  return CHUNK_ERROR_PATTERNS.some((pattern) => pattern.test(error.message))
}

/**
 * router.onError 的处理函数：chunk 加载失败时弹出 errors.chunkLoad 提示（调用时取词条，跟随当前语言），其他错误不处理。
 * @param error 路由导航抛出的错误
 * @returns 是否已提示
 */
export function handleRouterError(error: unknown): boolean {
  if (!isChunkLoadError(error)) return false
  ElMessage.error(t('errors.chunkLoad'))
  return true
}

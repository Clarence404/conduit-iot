/**
 * 语言切换（顶栏语言菜单、登录页、个人设置共用）：切换立即生效（setLocale，写本机偏好）；已登录时同时保存到账号（PUT /api/v1/me {locale}），
 * 保存失败只提示「语言偏好保存失败」，不回滚已切换的界面语言（国际化 A spec：切换立即生效，失败提示且保持）。
 */
import type { ComputedRef } from 'vue'
import { ElMessage } from 'element-plus'
import { meApi } from '@/api/me'
import { setLocale, t, useLocaleRef, type AppLocale } from '@/i18n'
import { useAuthStore } from '@/stores/auth'

/** 当前语言与切换函数 */
export function useLanguageSwitch(): { locale: ComputedRef<AppLocale>; switchTo(locale: AppLocale): Promise<void> } {
  const locale = useLocaleRef()
  const auth = useAuthStore()

  /**
   * 切换到指定语言：立即生效；已登录时保存到账号，成功后同步会话里的 user.locale，失败时提示且保持已切换的语言。
   * 未登录时记下选择，登录后由 auth store 存到账号。选择当前语言且账号已是该语言时什么也不做；账号还没保存过则照样保存。
   */
  async function switchTo(target: AppLocale): Promise<void> {
    if (!auth.isAuthenticated) {
      auth.chosenLocale = target
      setLocale(target)
      return
    }
    if (target === locale.value && auth.user?.locale === target) return
    setLocale(target)
    try {
      await meApi.update({ locale: target })
      if (auth.user) auth.user = { ...auth.user, locale: target }
    } catch {
      ElMessage.error(t('language.saveFailed'))
    }
  }

  return { locale, switchTo }
}

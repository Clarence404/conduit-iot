/**
 * 认证状态（Pinia）：access token 只放内存，页面刷新后靠 HttpOnly refresh Cookie 恢复。
 * 同时保存当前用户（有效角色、所属租户、代入者、是否需改密码）与「接口要求先改密码」标记，
 * 并提供进入/退出租户、修改密码、修改显示名称；这些操作返回的新会话都经 setSession 写入。
 * 登录、登出 / 清空、进入 / 退出租户时清除组织树缓存（换了身份或租户）；自动刷新 token 不清除。
 * 账号语言：每次签发会话（登录、用 refresh Cookie 恢复、进入 / 退出租户、改密码）后，user.locale 非空即切换界面语言并写入本机偏好，为空沿用本机（本人在登录页选过的存到账号）。
 */

import { defineStore } from 'pinia'
import { authApi } from '@/api/auth'
import { meApi } from '@/api/me'
import { platformApi } from '@/api/platform'
import type { TokenResponse, UpdateMeRequest, UserView } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import { currentLocale, isAppLocale, setLocale, type AppLocale } from '@/i18n'

export const useAuthStore = defineStore('auth', {
  state: () => ({
    token: null as string | null,
    user: null as UserView | null,
    /** 某个接口返回了 PASSWORD_CHANGE_REQUIRED（令牌带「需改密码」标记，即使 user 里还没体现） */
    passwordChangeRequired: false,
    /** 会话代数：每次签发（setSession）或清空会话时递增，供自动刷新判断自己是否已被更新的会话取代 */
    generation: 0,
    /** 登录前在登录页亲手选的语言（只在内存），登录后账号没有保存过语言时存进去；登出即清除 */
    chosenLocale: null as AppLocale | null,
  }),
  getters: {
    isAuthenticated: (state) => state.token !== null,
    /** 是否需要弹出强制修改密码对话框：已登录，且用户带标记或接口要求先改密码 */
    needsPasswordChange: (state) =>
      state.token !== null && (state.passwordChangeRequired || state.user?.mustChangePassword === true),
  },
  actions: {
    /**
     * 写入一次签发的会话（token 与用户），清除「接口要求先改密码」标记，并递增会话代数使在途的旧刷新作废；
     * 账号保存了界面语言时以它为准；为空沿用本机，并把本人刚在登录页选的语言存到账号——邮件与报表按账号的语言发。
     * 不能拿本机偏好当作本人的选择：共用浏览器时它可能是上一个人的。
     */
    setSession(res: TokenResponse) {
      this.generation++
      this.token = res.accessToken
      this.user = res.user
      this.passwordChangeRequired = false
      if (isAppLocale(res.user?.locale)) {
        setLocale(res.user.locale)
        this.chosenLocale = null
      } else if (res.user && !res.user.mustChangePassword && this.chosenLocale) {
        void this.saveLocale(this.chosenLocale)
        this.chosenLocale = null
      }
    },
    /** 把本机语言存到账号；尽力而为，失败不提示；会话已更换或又切换了语言时丢弃结果。 */
    async saveLocale(locale: AppLocale) {
      const generation = this.generation
      try {
        await meApi.update({ locale })
        if (this.user && this.generation === generation && currentLocale() === locale) this.user = { ...this.user, locale }
      } catch {
        // 不影响登录
      }
    },
    /** 用户名密码登录，成功后保存会话；失败时抛出接口错误，由调用方提示。 */
    async login(username: string, password: string) {
      this.setSession(await authApi.login(username, password))
      invalidateOrgTree()
    },
    /** 页面刷新后内存里的 token 没了，用 HttpOnly refresh Cookie 恢复会话；失败时清空并返回 false。 */
    async restore(): Promise<boolean> {
      try {
        this.setSession(await authApi.refresh())
        return true
      } catch {
        this.clear()
        return false
      }
    },
    /** 登出：通知服务端作废 refresh Cookie。无论请求成败都清空本地会话，失败异常仍会抛出。 */
    async logout() {
      try {
        await authApi.logout()
      } finally {
        this.clear()
      }
    },
    /** 平台管理员进入租户：换成代入令牌；失败时抛出接口错误，会话不变。 */
    async enterTenant(code: string) {
      this.setSession(await platformApi.enter(code))
      invalidateOrgTree()
    },
    /** 退出代入的租户，换回平台管理员自己的令牌。 */
    async exitTenant() {
      this.setSession(await authApi.exitTenant())
      invalidateOrgTree()
    },
    /** 修改自己的密码：成功后换用新令牌（不再带需改密码标记）；失败时抛出接口错误。 */
    async changePassword(oldPassword: string, newPassword: string) {
      this.setSession(await meApi.changePassword({ oldPassword, newPassword }))
    },
    /**
     * 修改自己的资料，用服务端返回的用户更新会话。传字符串或 null 为只改显示名称（null 即清除）；
     * 传对象时只提交其中出现的字段（显示名称、告警邮箱、告警邮件开关），缺省的字段服务端保持原值。
     */
    async updateProfile(patch: UpdateMeRequest | string | null) {
      this.user = await meApi.update(typeof patch === 'object' && patch !== null ? patch : { displayName: patch })
    },
    /** 清空本地会话（token、用户与改密码标记），不请求服务端；登录失效或登出时使用。 */
    clear() {
      invalidateOrgTree()
      this.generation++
      this.token = null
      this.user = null
      this.passwordChangeRequired = false
      this.chosenLocale = null
    },
  },
})

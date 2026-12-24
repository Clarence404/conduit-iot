<script setup lang="ts">
/**
 * 个人设置对话框（用户菜单「个人设置」）：「基本信息」显示用户名、角色与租户，可修改显示名称（留空即显示用户名）、告警邮箱（留空即清除）与「接收告警邮件」开关；
 * 保存时只提交有改动的字段（服务端对缺省字段保持原值），没有改动直接关闭；
 * 「修改密码」输入原密码与两次新密码（规则同强制改密码）；平台管理员代入租户期间不能修改密码，提示先退出租户。
 * 保存成功后更新会话、提示并关闭；错误显示在对话框内。
 * 「界面语言」选择与顶栏语言菜单一样立即生效并单独保存到账号（useLanguageSwitch），不随「保存」一起提交（国际化 A 裁定 9）。
 */
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { useAuthStore } from '@/stores/auth'
import { usePermission } from '@/composables/usePermission'
import { problemMessage } from '@/api/errors'
import { emailProblem, passwordProblem } from '@/utils/accountRules'
import { roleLabel } from '@/utils/permissions'
import type { UpdateMeRequest } from '@/api/types'
import { sessionsApi, type UserSession } from '@/api/sessions'
import { isAppLocale, useLocaleRef } from '@/i18n'
import { formatDateTime } from '@/utils/format'
import { LANGUAGE_OPTIONS } from '@/i18n/languages'
import { useLanguageSwitch } from '@/composables/useLanguageSwitch'

/** 当前界面语言：英文文案较长，列宽与标签宽度按它取值 */
const uiLocale = useLocaleRef()

const visible = defineModel<boolean>({ required: true })
const { t } = useI18n()
const { locale, switchTo } = useLanguageSwitch()
const auth = useAuthStore()
const { isImpersonating } = usePermission()

const tab = ref<'profile' | 'password' | 'sessions'>('profile')
const userSessions = ref<UserSession[]>([])
const sessionsLoading = ref(false)
const displayName = ref('')
const email = ref('')
const alarmEmailEnabled = ref(true)
const pw = reactive({ oldPassword: '', newPassword: '', confirm: '' })
const error = ref('')
const saving = ref(false)

// 每次打开都从当前会话重新填充，并回到「基本信息」；关闭时清掉密码与错误提示，避免残留
watch(
  visible,
  (open) => {
    if (!open) {
      pw.oldPassword = ''
      pw.newPassword = ''
      pw.confirm = ''
      error.value = ''
      return
    }
    tab.value = 'profile'
    displayName.value = auth.user?.displayName ?? ''
    email.value = auth.user?.email ?? ''
    alarmEmailEnabled.value = auth.user?.alarmEmailEnabled ?? true
    pw.oldPassword = ''
    pw.newPassword = ''
    pw.confirm = ''
    error.value = ''
  },
  { immediate: true },
)

watch(tab, () => {
  error.value = ''
  if (tab.value === 'sessions') void loadSessions()
})

async function loadSessions() {
  sessionsLoading.value = true
  try {
    userSessions.value = await sessionsApi.list()
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    sessionsLoading.value = false
  }
}

async function revokeSession(session: UserSession) {
  try {
    await sessionsApi.revoke(session.id)
    if (session.current) {
      auth.clear()
      visible.value = false
      window.location.assign('/login')
      return
    }
    await loadSessions()
    ElMessage.success(t('profile.sessionRevoked'))
  } catch (e) {
    error.value = problemMessage(e)
  }
}

async function revokeAllSessions() {
  try {
    await sessionsApi.revokeAll()
    auth.clear()
    visible.value = false
    window.location.assign('/login')
  } catch (e) {
    error.value = problemMessage(e)
  }
}

/** 界面语言选择：立即切换并单独保存（不等「保存」） */
function onLanguage(value: unknown) {
  if (isAppLocale(value)) void switchTo(value)
}

/** 保存个人资料：显示名称与邮箱去首尾空白、空白即清除；只提交有改动的字段，成功后关闭 */
async function saveProfile() {
  if (saving.value) return
  const name = displayName.value.trim()
  if (name.length > 64) {
    error.value = t('profile.displayNameTooLong')
    return
  }
  const mail = email.value.trim()
  if (mail && emailProblem(mail)) {
    error.value = t('profile.emailInvalid')
    return
  }
  const patch: UpdateMeRequest = {}
  if (name !== (auth.user?.displayName ?? '').trim()) patch.displayName = name || null
  if (mail !== (auth.user?.email ?? '').trim()) patch.email = mail || null
  if (alarmEmailEnabled.value !== (auth.user?.alarmEmailEnabled ?? true)) patch.alarmEmailEnabled = alarmEmailEnabled.value
  if (Object.keys(patch).length === 0) {
    visible.value = false
    return
  }
  saving.value = true
  error.value = ''
  try {
    await auth.updateProfile(patch)
    ElMessage.success(t('profile.saved'))
    visible.value = false
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}

/** 修改密码：原密码必填、新密码合规、两次一致；成功后换用新令牌并关闭 */
async function savePassword() {
  if (saving.value) return
  error.value = ''
  if (!pw.oldPassword) {
    error.value = t('account.oldPasswordRequired')
    return
  }
  const problem = passwordProblem(pw.newPassword)
  if (problem) {
    error.value = problem
    return
  }
  if (pw.newPassword !== pw.confirm) {
    error.value = t('account.passwordMismatch')
    return
  }
  saving.value = true
  try {
    await auth.changePassword(pw.oldPassword, pw.newPassword)
    ElMessage.success(t('account.passwordChanged'))
    visible.value = false
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="t('profile.title')" width="min(480px, 92vw)" :close-on-click-modal="false" append-to-body>
    <el-alert v-if="error" class="error" type="error" :title="error" show-icon :closable="false" />
    <el-tabs v-model="tab">
      <el-tab-pane :label="t('profile.tabProfile')" name="profile">
        <el-form :label-width="uiLocale === 'en' ? '160px' : '104px'" @submit.prevent="saveProfile">
          <el-form-item :label="t('profile.username')">{{ auth.user?.username }}</el-form-item>
          <el-form-item :label="t('profile.role')">{{ auth.user ? roleLabel(auth.user.role) : '' }}</el-form-item>
          <el-form-item v-if="auth.user?.tenantName" :label="t('profile.tenant')">{{ auth.user.tenantName }}</el-form-item>
          <el-form-item :label="t('profile.displayName')">
            <el-input v-model="displayName" maxlength="64" :placeholder="t('profile.displayNamePlaceholder')" />
          </el-form-item>
          <el-form-item :label="t('profile.email')">
            <el-input v-model="email" maxlength="254" :placeholder="t('profile.emailPlaceholder')" />
          </el-form-item>
          <el-form-item :label="t('profile.alarmEmail')">
            <el-switch v-model="alarmEmailEnabled" />
          </el-form-item>
          <el-form-item :label="t('profile.language')">
            <el-select :model-value="locale" data-test="profile-language" style="width: 160px" @change="onLanguage">
              <el-option v-for="o in LANGUAGE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
            </el-select>
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="saving" @click="saveProfile">{{ t('common.save') }}</el-button>
          </el-form-item>
        </el-form>
      </el-tab-pane>
      <el-tab-pane :label="t('profile.tabPassword')" name="password">
        <el-alert
          v-if="isImpersonating"
          type="info"
          show-icon
          :closable="false"
          :title="t('profile.impersonatingNoPassword')"
        />
        <el-form v-else :label-width="uiLocale === 'en' ? '170px' : '96px'" @submit.prevent="savePassword">
          <el-form-item :label="t('account.oldPassword')">
            <el-input v-model="pw.oldPassword" type="password" show-password autocomplete="current-password" />
          </el-form-item>
          <el-form-item :label="t('account.newPassword')">
            <el-input v-model="pw.newPassword" type="password" show-password autocomplete="new-password" :placeholder="t('account.passwordPlaceholder')" />
          </el-form-item>
          <el-form-item :label="t('account.confirmPassword')">
            <el-input v-model="pw.confirm" type="password" show-password autocomplete="new-password" />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" :loading="saving" @click="savePassword">{{ t('account.changePassword') }}</el-button>
          </el-form-item>
        </el-form>
      </el-tab-pane>
      <el-tab-pane :label="t('profile.tabSessions')" name="sessions">
        <div class="session-actions">
          <el-button :loading="sessionsLoading" @click="loadSessions">{{ t('profile.refresh') }}</el-button>
          <el-button type="danger" plain @click="revokeAllSessions">{{ t('profile.revokeAll') }}</el-button>
        </div>
        <el-empty v-if="!sessionsLoading && !userSessions.length" :description="t('profile.noSessions')" />
        <div v-for="session in userSessions" :key="session.id" class="session-row">
          <div>
            <strong>{{ session.current ? t('profile.currentSession') : t('profile.otherSession') }}</strong>
            <div>{{ t('profile.loginAt', { time: formatDateTime(session.createdAt) }) }}</div>
            <small>{{ session.revokedAt ? t('profile.revoked') : new Date(session.expiresAt) < new Date() ? t('profile.expired') : t('profile.active') }}</small>
          </div>
          <el-button v-if="!session.revokedAt" size="small" @click="revokeSession(session)">{{ t('profile.revoke') }}</el-button>
        </div>
      </el-tab-pane>
    </el-tabs>
  </el-dialog>
</template>

<style scoped>
.error {
  margin-bottom: var(--cd-space-3);
}
.session-actions { display: flex; justify-content: space-between; margin-bottom: 12px; }
.session-row { display: flex; justify-content: space-between; align-items: center; padding: 12px 0; border-bottom: 1px solid var(--el-border-color-light); }
</style>

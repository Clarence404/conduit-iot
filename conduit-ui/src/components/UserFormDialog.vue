<script setup lang="ts">
/**
 * 新建/编辑用户对话框：新建时填写用户名、显示名称、角色与初始密码（对方首次登录须修改）；编辑时改显示名称、角色与告警邮箱（留空即清除），
 * 编辑自己时角色锁定（editingSelf）。提交前按账号规则校验，错误显示在对话框内；成功后发出 saved（保存后的用户）并关闭。
 */
import { computed, reactive, ref, watch } from 'vue'
import { userApi } from '@/api/users'
import { problemMessage } from '@/api/errors'
import type { TenantRole, TenantUserView, UpdateUserRequest } from '@/api/types'
import { t, useLocaleRef } from '@/i18n'
import { emailProblem, passwordProblem, usernameProblem } from '@/utils/accountRules'
import { roleLabel } from '@/utils/permissions'

const visible = defineModel<boolean>({ required: true })
const locale = useLocaleRef()
const props = withDefaults(defineProps<{ user: TenantUserView | null; editingSelf?: boolean }>(), { editingSelf: false })
const emit = defineEmits<{ saved: [user: TenantUserView] }>()

const form = reactive({ username: '', displayName: '', role: 'TENANT_VIEWER' as TenantRole, password: '', email: '' })
const error = ref('')
const saving = ref(false)
/** 是否在编辑已有用户（否则为新建） */
const editing = computed(() => props.user !== null)

// 每次打开都按当前要编辑的用户重置表单；关闭时清掉密码与错误提示，避免残留
watch(
  visible,
  (open) => {
    if (!open) {
      form.password = ''
      error.value = ''
      return
    }
    form.username = props.user?.username ?? ''
    form.displayName = props.user?.displayName ?? ''
    form.role = props.user?.role ?? 'TENANT_VIEWER'
    form.password = ''
    form.email = props.user?.email ?? ''
    error.value = ''
  },
  { immediate: true },
)

/** 校验表单，返回第一条错误；编辑时只校验显示名称长度 */
function validate(): string | null {
  if (form.displayName.trim().length > 64) return t('profile.displayNameTooLong')
  if (editing.value) return form.email.trim() && emailProblem(form.email.trim()) ? t('profile.emailInvalid') : null
  return usernameProblem(form.username.trim()) ?? passwordProblem(form.password)
}

/** 校验并保存（新建或编辑）；保存中忽略重复点击 */
async function submit() {
  if (saving.value) return
  error.value = validate() ?? ''
  if (error.value) return
  saving.value = true
  const displayName = form.displayName.trim() || null
  try {
    // 邮箱只在与打开时不同才提交（清空为 null），避免陈旧列表覆盖他人刚改的邮箱
    const email = form.email.trim()
    const patch: UpdateUserRequest = { displayName, role: form.role }
    if (props.user && email !== (props.user.email ?? '')) patch.email = email || null
    const saved = props.user
      ? await userApi.update(props.user.username, patch)
      : await userApi.create({ username: form.username.trim(), displayName, role: form.role, password: form.password })
    visible.value = false
    emit('saved', saved)
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="$t(editing ? 'userAdmin.editTitle' : 'userAdmin.create')" width="min(480px, 92vw)" :close-on-click-modal="false">
    <el-form :label-width="locale === 'en' ? '130px' : '96px'" @submit.prevent="submit">
      <el-alert v-if="error" class="error" type="error" :title="error" show-icon :closable="false" />
      <el-form-item :label="$t('userAdmin.username')" :required="!editing">
        <el-input v-model="form.username" :disabled="editing" maxlength="32" autocomplete="off" />
      </el-form-item>
      <el-form-item :label="$t('userAdmin.displayName')">
        <el-input v-model="form.displayName" maxlength="64" :placeholder="$t('userAdmin.displayNamePlaceholder')" />
      </el-form-item>
      <el-form-item :label="$t('userAdmin.role')" required>
        <el-radio-group v-model="form.role" :disabled="editingSelf">
          <el-radio value="TENANT_ADMIN">{{ roleLabel('TENANT_ADMIN') }}</el-radio>
          <el-radio value="TENANT_VIEWER">{{ roleLabel('TENANT_VIEWER') }}</el-radio>
        </el-radio-group>
        <div v-if="editingSelf" class="cd-muted hint">{{ $t('userAdmin.cannotChangeOwnRole') }}</div>
      </el-form-item>
      <el-form-item v-if="editing" :label="$t('userAdmin.alarmEmail')">
        <el-input v-model="form.email" maxlength="254" :placeholder="$t('userAdmin.emailPlaceholder')" />
        <div v-if="user && user.alarmEmailEnabled === false" class="cd-muted hint">{{ $t('userAdmin.emailOffHint') }}</div>
      </el-form-item>
      <el-form-item v-if="!editing" :label="$t('userAdmin.initialPassword')" required>
        <el-input v-model="form.password" type="password" show-password autocomplete="new-password" :placeholder="$t('account.passwordPlaceholder')" />
        <div class="cd-muted hint">{{ $t('userAdmin.firstLoginHint') }}</div>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="submit">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.error {
  margin-bottom: var(--cd-space-3);
}
.hint {
  width: 100%;
  margin-top: var(--cd-space-1);
  font-size: 12px;
}
</style>

<script setup lang="ts">
/** 接受邀请页：按链接 token 预览邀请，设置密码（两次一致且符合账号规则）后启用账号并跳到登录。 */
import { onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { invitationsApi } from '@/api/invitations'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { passwordProblem } from '@/utils/accountRules'

const route = useRoute()
const router = useRouter()
const token = typeof route.query.token === 'string' ? route.query.token : ''
const invitation = ref<{ username: string; email: string; tenant_name: string } | null>(null)
const password = ref('')
const confirm = ref('')
const error = ref('')
const busy = ref(false)

onMounted(async () => {
  try { invitation.value = await invitationsApi.preview(token) }
  catch (e) { error.value = problemMessage(e) }
})

async function accept() {
  error.value = passwordProblem(password.value) ?? ''
  if (!error.value && password.value !== confirm.value) error.value = t('invitation.mismatch')
  if (error.value) return
  busy.value = true
  try {
    await invitationsApi.accept(token, password.value)
    ElMessage.success(t('invitation.activated'))
    await router.replace('/login')
  } catch (e) { error.value = problemMessage(e) }
  finally { busy.value = false }
}
</script>

<template>
  <main class="invitation-page">
    <el-card class="invitation-card">
      <h1>{{ $t('invitation.acceptTitle') }}</h1>
      <el-alert v-if="error" type="error" :title="error" show-icon :closable="false" />
      <template v-if="invitation">
        <p>{{ $t('invitation.tenant', { tenant: invitation.tenant_name }) }}</p>
        <p>{{ $t('invitation.account', { username: invitation.username, email: invitation.email }) }}</p>
        <el-form @submit.prevent="accept">
          <el-form-item :label="$t('invitation.password')"><el-input v-model="password" type="password" show-password autocomplete="new-password" /></el-form-item>
          <el-form-item :label="$t('invitation.confirm')"><el-input v-model="confirm" type="password" show-password autocomplete="new-password" /></el-form-item>
          <el-button type="primary" :loading="busy" @click="accept">{{ $t('invitation.accept') }}</el-button>
        </el-form>
      </template>
    </el-card>
  </main>
</template>

<style scoped>
.invitation-page { min-height: 100vh; display: grid; place-items: center; padding: 24px; }
.invitation-card { width: min(480px, 100%); }
</style>

<script setup lang="ts">
/** 邮件邀请管理（租户用户页）：创建邀请、列出历史与状态、撤销待接受的邀请；状态以内部键判断，显示文字按当前语言取。 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { invitationsApi, type Invitation } from '@/api/invitations'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'

const visible = defineModel<boolean>({ required: true })
const rows = ref<Invitation[]>([])
const email = ref('')
const username = ref('')
const role = ref<Invitation['role']>('TENANT_VIEWER')
const busy = ref(false)
const error = ref('')

watch(visible, (open) => { if (open) void load() })
async function load() {
  try { rows.value = await invitationsApi.list() }
  catch (e) { error.value = problemMessage(e) }
}
async function send() {
  busy.value = true
  error.value = ''
  try {
    await invitationsApi.create({ email: email.value, username: username.value, role: role.value })
    ElMessage.success(t('invitation.sent'))
    email.value = ''; username.value = ''
    await load()
  } catch (e) { error.value = problemMessage(e) }
  finally { busy.value = false }
}
async function revoke(id: string) {
  try { await invitationsApi.revoke(id); await load(); ElMessage.success(t('invitation.revokedDone')) }
  catch (e) { error.value = problemMessage(e) }
}
/** 邀请状态（内部键） */
function state(row: Invitation): 'accepted' | 'revoked' | 'expired' | 'pending' {
  if (row.accepted_at) return 'accepted'
  if (row.revoked_at) return 'revoked'
  if (new Date(row.expires_at) < new Date()) return 'expired'
  return 'pending'
}
</script>

<template>
  <el-dialog v-model="visible" :title="$t('invitation.title')" width="min(760px, 96vw)" append-to-body>
    <el-alert v-if="error" type="error" :title="error" show-icon :closable="false" />
    <el-form inline @submit.prevent="send">
      <el-form-item :label="$t('invitation.email')"><el-input v-model="email" type="email" :placeholder="$t('invitation.emailPlaceholder')" /></el-form-item>
      <el-form-item :label="$t('userAdmin.username')"><el-input v-model="username" :placeholder="$t('invitation.usernamePlaceholder')" /></el-form-item>
      <el-form-item :label="$t('userAdmin.role')">
        <el-select v-model="role" style="width: 180px">
          <el-option :label="$t('invitation.viewer')" value="TENANT_VIEWER" />
          <el-option :label="$t('invitation.admin')" value="TENANT_ADMIN" />
        </el-select>
      </el-form-item>
      <el-form-item><el-button type="primary" :loading="busy" @click="send">{{ $t('invitation.send') }}</el-button></el-form-item>
    </el-form>
    <el-table :data="rows" max-height="360">
      <el-table-column prop="username" :label="$t('userAdmin.username')" />
      <el-table-column prop="email" :label="$t('invitation.email')" />
      <el-table-column :label="$t('common.status')" width="90"><template #default="{ row }">{{ $t(`invitation.state.${state(row)}`) }}</template></el-table-column>
      <el-table-column :label="$t('common.actions')" width="90">
        <template #default="{ row }"><el-button v-if="state(row) === 'pending'" link type="danger" @click="revoke(row.id)">{{ $t('invitation.revoke') }}</el-button></template>
      </el-table-column>
    </el-table>
  </el-dialog>
</template>

<script setup lang="ts">
/** 自定义角色管理：预置角色只读，权限码来自服务端目录，绑定中的角色由服务端保护。 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { authorizationApi, type RoleDefinition, type RoleInput } from '@/api/authorization'
import { problemMessage } from '@/api/errors'
import { t, useLocaleRef } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { builtinRoleName } from '@/utils/permissions'

const visible = defineModel<boolean>({ required: true })
const locale = useLocaleRef()
const roles = ref<RoleDefinition[]>([])
const catalog = ref<string[]>([])
const loading = ref(false)
const saving = ref(false)
const ready = ref(false)
const error = ref('')
const editing = ref(false)
const editingKey = ref<string | null>(null)
const form = ref<RoleInput>({ roleKey: '', name: '', scopeMask: 'PROJECT', status: 'ACTIVE', permissions: [] })
let generation = 0
async function load() {
  const id = ++generation
  loading.value = true; ready.value = false; error.value = ''
  try {
    const [r, p] = await Promise.all([authorizationApi.roles(), authorizationApi.permissionCatalog()])
    if (id !== generation) return
    roles.value = r; catalog.value = [...p].sort(); ready.value = true
  } catch (e) { if (id === generation) error.value = problemMessage(e) }
  finally { if (id === generation) loading.value = false }
}
watch(visible, (open) => { if (open) void load(); else generation++ }, { immediate: true })
function create() {
  editing.value = true
  editingKey.value = null
  form.value = { roleKey: 'CUSTOM_', name: '', scopeMask: 'PROJECT', status: 'ACTIVE', permissions: [] }
}
function edit(row: RoleDefinition) {
  editing.value = true
  editingKey.value = row.role_key
  form.value = { roleKey: row.role_key, name: row.name, scopeMask: row.scope_mask,
    status: row.status as RoleInput['status'], permissions: [...row.permissions] }
}
async function save() {
  if (!ready.value || saving.value) return
  saving.value = true; error.value = ''
  try {
    if (editingKey.value) await authorizationApi.updateRole(editingKey.value, form.value)
    else await authorizationApi.createRole(form.value)
    ElMessage.success(t('roleAdmin.saved'))
    editing.value = false
    await load()
  } catch (e) { error.value = problemMessage(e) }
  finally { saving.value = false }
}
async function remove(row: RoleDefinition) {
  try { await confirmAction(t('roleAdmin.deleteConfirm', { name: builtinRoleName(row) }), t('roleAdmin.deleteTitle'), { type: 'warning' }) }
  catch { return }
  try { await authorizationApi.deleteRole(row.role_key); ElMessage.success(t('common.deleted')); await load() }
  catch (e) { error.value = problemMessage(e) }
}
</script>
<template>
  <el-dialog v-model="visible" :title="$t('roleAdmin.title')" width="780px" :close-on-click-modal="false">
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div v-loading="loading">
      <el-button v-if="ready && !editing" type="primary" @click="create">{{ $t('roleAdmin.create') }}</el-button>
      <el-table v-if="!editing" :data="roles" style="margin-top:12px">
        <el-table-column prop="name" :label="$t('roleAdmin.role')" min-width="150"><template #default="{row}">{{ builtinRoleName(row) }}<div class="cd-muted">{{ row.role_key }}</div></template></el-table-column>
        <el-table-column prop="scope_mask" :label="$t('roleAdmin.scopes')" min-width="135" />
        <el-table-column :label="$t('roleAdmin.permissionCount')" width="110"><template #default="{row}">{{ row.permissions.length }}</template></el-table-column>
        <el-table-column :label="$t('common.status')" width="90"><template #default="{row}">{{ $t(row.status === 'ACTIVE' ? 'common.enabled' : 'roleAdmin.inactive') }}</template></el-table-column>
        <el-table-column :label="$t('common.actions')" width="130"><template #default="{row}"><template v-if="!row.built_in"><el-button link type="primary" @click="edit(row)">{{ $t('common.edit') }}</el-button><el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button></template><span v-else class="cd-muted">{{ $t('roleAdmin.builtIn') }}</span></template></el-table-column>
      </el-table>
      <el-form v-else :label-width="locale === 'en' ? '120px' : '90px'" style="margin-top:16px">
        <el-form-item :label="$t('roleAdmin.roleKey')" required><el-input v-model="form.roleKey" :disabled="!!editingKey" placeholder="CUSTOM_INSPECTOR" /></el-form-item>
        <el-form-item :label="$t('common.name')" required><el-input v-model="form.name" /></el-form-item>
        <el-form-item :label="$t('roleAdmin.scope')" required><el-select v-model="form.scopeMask"><el-option :label="$t('roleAdmin.scopeTenant')" value="TENANT"/><el-option :label="$t('roleAdmin.scopeProject')" value="PROJECT"/><el-option :label="$t('roleAdmin.scopeSite')" value="SITE"/><el-option :label="$t('roleAdmin.scopeProjectSite')" value="PROJECT,SITE"/><el-option :label="$t('roleAdmin.scopeAll')" value="TENANT,PROJECT,SITE"/></el-select></el-form-item>
        <el-form-item :label="$t('common.status')"><el-select v-model="form.status"><el-option :label="$t('common.enabled')" value="ACTIVE"/><el-option :label="$t('roleAdmin.inactive')" value="DISABLED"/></el-select></el-form-item>
        <el-form-item :label="$t('roleAdmin.permissions')" required><el-checkbox-group v-model="form.permissions" class="permission-grid"><el-checkbox v-for="p in catalog" :key="p" :value="p">{{ p }}</el-checkbox></el-checkbox-group></el-form-item>
        <div class="form-actions"><el-button @click="editing = false">{{ $t('roleAdmin.back') }}</el-button><el-button type="primary" :loading="saving" :disabled="!ready" @click="save">{{ $t('roleAdmin.save') }}</el-button></div>
      </el-form>
    </div>
  </el-dialog>
</template>
<style scoped>
.permission-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:4px 12px; }
.form-actions { display:flex; justify-content:flex-end; gap:8px; }
</style>

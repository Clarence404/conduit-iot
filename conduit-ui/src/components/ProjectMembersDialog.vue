<script setup lang="ts">
/** 项目成员委派：仅编辑当前项目绑定，服务端禁止修改租户/其他项目权限。 */
import { ref, watch } from 'vue'
import { builtinRoleName } from '@/utils/permissions'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { authorizationApi, type Binding, type RoleDefinition } from '@/api/authorization'
import { siteApi } from '@/api/organization'
import type { SiteView } from '@/api/types'
import { problemMessage } from '@/api/errors'

const { t } = useI18n()
const visible = defineModel<boolean>({ required: true })
const props = defineProps<{ projectCode: string; projectName: string }>()
const members = ref<{ username: string; display_name: string; status: string }[]>([])
const roles = ref<RoleDefinition[]>([])
const sites = ref<SiteView[]>([])
const username = ref('')
const bindings = ref<Binding[]>([])
const editing = ref(false)
const loading = ref(false)
const saving = ref(false)
const ready = ref(false)
const error = ref('')
let generation = 0
async function load() {
  const id = ++generation; ready.value = false; loading.value = true; error.value = ''; editing.value = false
  try {
    const [m, r, s] = await Promise.all([authorizationApi.projectMembers(props.projectCode), authorizationApi.projectRoles(props.projectCode), siteApi.list()])
    if (id !== generation) return
    members.value = m; roles.value = r; sites.value = s.filter((x) => x.projectCode === props.projectCode); ready.value = true
  } catch (e) { if (id === generation) error.value = problemMessage(e) }
  finally { if (id === generation) loading.value = false }
}
watch(() => [visible.value, props.projectCode], ([open]) => { if (open) void load(); else generation++ }, { immediate: true })
function newBinding(): Binding {
  const role = roles.value[0]
  return { roleKey: role?.role_key ?? '', scopeType: role?.scope_mask.includes('PROJECT') ? 'PROJECT' : 'SITE',
    projectCode: props.projectCode, siteCode: null }
}
function add() { username.value = ''; bindings.value = [newBinding()]; editing.value = true }
async function edit(target: string) {
  const id = ++generation; loading.value = true; ready.value = false; error.value = ''
  try {
    const rows = await authorizationApi.projectBindings(props.projectCode, target)
    if (id !== generation) return
    username.value = target
    bindings.value = rows.map((b) => ({ roleKey: b.role_key, scopeType: b.scope_type, projectCode: props.projectCode, siteCode: b.site_code ?? null }))
    editing.value = true; ready.value = true
  } catch (e) { if (id === generation) error.value = problemMessage(e) }
  finally { if (id === generation) loading.value = false }
}
async function save() {
  const target = username.value.trim()
  if (!target || !ready.value || saving.value) return
  saving.value = true; error.value = ''
  try {
    await authorizationApi.replaceProjectBindings(props.projectCode, target, bindings.value)
    ElMessage.success(t('projectMembers.saved'))
    await load()
  } catch (e) { error.value = problemMessage(e) }
  finally { saving.value = false }
}
</script>
<template>
  <el-dialog v-model="visible" :title="$t('projectMembers.title', { name: projectName })" width="780px" :close-on-click-modal="false">
    <el-alert :title="$t('projectMembers.alert')" type="warning" :closable="false" />
    <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-top:8px" />
    <div v-loading="loading" style="min-height:100px;margin-top:12px">
      <template v-if="!editing">
        <el-button :disabled="!ready || roles.length === 0" type="primary" @click="add">{{ $t('projectMembers.addUser') }}</el-button>
        <el-table :data="members" style="margin-top:12px">
          <el-table-column prop="username" :label="$t('projectMembers.username')" />
          <el-table-column prop="display_name" :label="$t('projectMembers.displayName')" />
          <el-table-column prop="status" :label="$t('projectMembers.status')" width="100" />
          <el-table-column :label="$t('common.actions')" width="110"><template #default="{row}"><el-button link type="primary" @click="edit(row.username)">{{ $t('projectMembers.manage') }}</el-button></template></el-table-column>
        </el-table>
      </template>
      <template v-else>
        <el-input v-model="username" :disabled="members.some(m => m.username === username)" :placeholder="$t('projectMembers.usernamePlaceholder')" style="margin-bottom:12px" />
        <div v-for="(b, index) in bindings" :key="index" class="binding">
          <el-select v-model="b.roleKey" :aria-label="$t('projectMembers.role')" @change="b.scopeType = 'PROJECT'; b.siteCode = null"><el-option v-for="r in roles" :key="r.role_key" :value="r.role_key" :label="builtinRoleName(r)" /></el-select>
          <el-select v-model="b.scopeType" :aria-label="$t('projectMembers.scope')" @change="b.siteCode = null"><el-option v-for="s in (roles.find(r => r.role_key === b.roleKey)?.scope_mask.split(',').filter(s => s !== 'TENANT') ?? [])" :key="s" :value="s" :label="s === 'PROJECT' ? $t('projectMembers.wholeProject') : $t('projectMembers.siteScope')" /></el-select>
          <el-select v-if="b.scopeType === 'SITE'" v-model="b.siteCode" :aria-label="$t('projectMembers.site')"><el-option v-for="s in sites" :key="s.code" :value="s.code" :label="s.name" /></el-select>
          <el-button link type="danger" @click="bindings.splice(index,1)">{{ $t('projectMembers.remove') }}</el-button>
        </div>
        <el-button :disabled="roles.length === 0" @click="bindings.push(newBinding())">{{ $t('projectMembers.addBinding') }}</el-button>
        <div class="actions"><el-button @click="editing = false">{{ $t('projectMembers.back') }}</el-button><el-button type="primary" :disabled="!ready" :loading="saving" @click="save">{{ $t('common.save') }}</el-button></div>
      </template>
    </div>
  </el-dialog>
</template>
<style scoped>
.binding { display:flex; gap:8px; margin:8px 0; }
.binding .el-select { width:170px; }
.actions { display:flex; justify-content:flex-end; gap:8px; margin-top:12px; }
</style>

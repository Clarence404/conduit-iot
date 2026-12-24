<script setup lang="ts">
/** 用户资源授权：多条角色/范围取并集；切换目标丢弃旧响应，加载成功之前禁止保存。 */
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { authorizationApi, type Binding, type RoleDefinition } from '@/api/authorization'
import { projectApi, siteApi } from '@/api/organization'
import type { ProjectView, SiteView } from '@/api/types'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { builtinRoleName } from '@/utils/permissions'
const visible = defineModel<boolean>({ required: true })
const props = defineProps<{ username: string }>()
const roles = ref<RoleDefinition[]>([])
const projects = ref<ProjectView[]>([])
const sites = ref<SiteView[]>([])
const bindings = ref<Binding[]>([])
const loading = ref(false)
const ready = ref(false)
const saving = ref(false)
const error = ref('')
let generation = 0
watch(() => [visible.value, props.username] as const, async ([open, username]) => {
  const id = ++generation
  ready.value = false
  if (!open) return
  loading.value = true
  error.value = ''
  try {
    const [r, p, s, b] = await Promise.all([authorizationApi.roles(), projectApi.list(), siteApi.list(), authorizationApi.bindings(username)])
    if (id !== generation) return
    roles.value = r; projects.value = p; sites.value = s
    bindings.value = b.map((v) => ({ roleKey: v.role_key, scopeType: v.scope_type, projectCode: v.project_code ?? null, siteCode: v.site_code ?? null }))
    ready.value = true
  } catch (e) { if (id === generation) error.value = problemMessage(e) }
  finally { if (id === generation) loading.value = false }
}, { immediate: true })
/** 范围类型的显示名称（按当前语言） */
function scopeLabel(scope: string): string {
  return { TENANT: t('authz.scopeTenant'), PROJECT: t('authz.scopeProject'), SITE: t('authz.scopeSite') }[scope] ?? scope
}
function resetScope(b: Binding) { b.projectCode = null; b.siteCode = null }
async function save() {
  if (!ready.value || saving.value) return
  saving.value = true
  try {
    await authorizationApi.replace(props.username, bindings.value)
    ElMessage.success(t('authz.saved'))
    visible.value = false
  } catch (e) { error.value = problemMessage(e) }
  finally { saving.value = false }
}
</script>
<template>
  <el-dialog v-model="visible" :title="$t('authz.title', { name: username })" width="760px" :close-on-click-modal="false">
    <el-alert :title="$t('authz.warning')" type="warning" :closable="false" show-icon />
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <div v-loading="loading" class="bindings">
      <div v-for="(b, index) in bindings" :key="index" class="binding">
        <el-select v-model="b.roleKey" :placeholder="$t('authz.role')" :aria-label="$t('authz.role')" @change="b.scopeType = ''; resetScope(b)">
          <el-option v-for="r in roles.filter((r) => r.status === 'ACTIVE')" :key="r.role_key" :value="r.role_key" :label="builtinRoleName(r)" />
        </el-select>
        <el-select v-model="b.scopeType" :placeholder="$t('authz.scope')" :aria-label="$t('authz.scope')" @change="resetScope(b)">
          <el-option v-for="s in (roles.find((r) => r.role_key === b.roleKey)?.scope_mask.split(',') ?? [])" :key="s" :value="s" :label="scopeLabel(s)" />
        </el-select>
        <el-select v-if="b.scopeType !== 'TENANT'" v-model="b.projectCode" :placeholder="$t('authz.project')" :aria-label="$t('authz.project')" @change="b.siteCode = null">
          <el-option v-for="p in projects" :key="p.code" :value="p.code" :label="p.name" />
        </el-select>
        <el-select v-if="b.scopeType === 'SITE'" v-model="b.siteCode" :placeholder="$t('authz.site')" :aria-label="$t('authz.site')">
          <el-option v-for="s in sites.filter((s) => s.projectCode === b.projectCode)" :key="s.code" :value="s.code" :label="s.name" />
        </el-select>
        <el-button type="danger" link @click="bindings.splice(index, 1)">{{ $t('authz.remove') }}</el-button>
      </div>
      <el-button :disabled="!ready" @click="bindings.push({ roleKey: 'VIEWER', scopeType: 'PROJECT', projectCode: null, siteCode: null })">{{ $t('authz.add') }}</el-button>
    </div>
    <template #footer><el-button @click="visible = false">{{ $t('common.cancel') }}</el-button><el-button type="primary" :disabled="!ready" :loading="saving" @click="save">{{ $t('authz.save') }}</el-button></template>
  </el-dialog>
</template>
<style scoped>
.bindings { padding: 16px 0; min-height: 80px; }
.binding { display: flex; gap: 8px; margin-bottom: 12px; flex-wrap: wrap; }
.binding .el-select { width: 150px; }
.el-alert + .el-alert { margin-top: 12px; }
</style>

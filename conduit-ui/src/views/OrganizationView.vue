<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { assetApi, customerApi, projectApi, siteApi } from '@/api/organization'
import { problemMessage } from '@/api/errors'
import type { AssetView, CustomerView, OrganizationStatus, ProjectView, SiteView } from '@/api/types'
import { usePermission } from '@/composables/usePermission'
import PageHeader from '@/components/PageHeader.vue'
import ProjectMembersDialog from '@/components/ProjectMembersDialog.vue'
import { confirmAction } from '@/utils/confirm'
import { useLocaleRef } from '@/i18n'

/** 当前界面语言：英文文案较长，列宽与标签宽度按它取值 */
const locale = useLocaleRef()

type Kind = 'customer' | 'project' | 'site' | 'asset'
type Row = CustomerView | ProjectView | SiteView | AssetView
const { t } = useI18n()
const { can } = usePermission()
const canWrite = computed(() => can(`${active.value}.manage`, active.value === 'customer'))
const canCreate = computed(() => can(`${active.value}.manage`, active.value === 'customer' || active.value === 'project'))
function rowCan(row: Row) { return row.permissions ? row.permissions.includes(`${active.value}.manage`) : canWrite.value }
const active = ref<Kind>('project')
const loading = ref(false)
const customers = ref<CustomerView[]>([])
const projects = ref<ProjectView[]>([])
const sites = ref<SiteView[]>([])
const assets = ref<AssetView[]>([])
const dialog = ref(false)
const membersDialog = ref(false)
const memberProject = ref<ProjectView | null>(null)
const editing = ref<Row | null>(null)
const saving = ref(false)
const form = reactive({ code: '', name: '', status: 'ACTIVE' as OrganizationStatus, customerCode: '', projectCode: '', timezone: 'Asia/Shanghai', siteCode: '', parentCode: '', type: '' })

const rows = computed<Row[]>(() => ({ customer: customers.value, project: projects.value, site: sites.value, asset: assets.value })[active.value])
/** 当前标签页对象的名称（句中用小写形式）与复数（空态用），按当前语言 */
const kindName = computed(() => t(`organization.kind.${active.value}`))
const kindPlural = computed(() => t(`organization.plural.${active.value}`))

async function load() {
  loading.value = true
  try {
    ;[customers.value, projects.value, sites.value, assets.value] = await Promise.all([
      customerApi.list(), projectApi.list(), siteApi.list(), assetApi.list(),
    ])
  } catch (e) { ElMessage.error(problemMessage(e)) } finally { loading.value = false }
}

function openCreate() {
  editing.value = null
  Object.assign(form, { code: '', name: '', status: 'ACTIVE', customerCode: '', projectCode: projects.value[0]?.code ?? '', timezone: 'Asia/Shanghai', siteCode: sites.value[0]?.code ?? '', parentCode: '', type: '' })
  dialog.value = true
}

function openEdit(row: Row) {
  editing.value = row
  Object.assign(form, { code: row.code, name: row.name, status: row.status, customerCode: 'customerCode' in row ? row.customerCode ?? '' : '', projectCode: 'projectCode' in row ? row.projectCode : '', timezone: 'timezone' in row ? row.timezone : 'Asia/Shanghai', siteCode: 'siteCode' in row ? row.siteCode : '', parentCode: 'parentCode' in row ? row.parentCode ?? '' : '', type: 'type' in row ? row.type ?? '' : '' })
  dialog.value = true
}

async function save() {
  if (!form.code.trim() || !form.name.trim()) return ElMessage.warning(t('organization.codeNameRequired'))
  saving.value = true
  try {
    const common = { code: form.code.trim(), name: form.name.trim(), status: form.status }
    const input = active.value === 'customer' ? common
      : active.value === 'project' ? { ...common, customerCode: form.customerCode || null }
      : active.value === 'site' ? { ...common, projectCode: form.projectCode, timezone: form.timezone }
      : { ...common, siteCode: form.siteCode, parentCode: form.parentCode || null, type: form.type || null }
    const api = { customer: customerApi, project: projectApi, site: siteApi, asset: assetApi }[active.value] as any
    await (editing.value ? api.update(editing.value.code, input) : api.create(input))
    dialog.value = false
    ElMessage.success(t('common.saved'))
    await load()
  } catch (e) { ElMessage.error(problemMessage(e)) } finally { saving.value = false }
}

async function remove(row: Row) {
  try { await confirmAction(t('organization.deleteConfirm', { kind: kindName.value, name: row.name }), t('organization.deleteTitle'), { type: 'warning' }) } catch { return }
  try {
    const api = { customer: customerApi, project: projectApi, site: siteApi, asset: assetApi }[active.value] as any
    await api.remove(row.code); ElMessage.success(t('common.deleted')); await load()
  } catch (e) { ElMessage.error(problemMessage(e)) }
}

function relation(row: Row) {
  if ('siteCode' in row) return row.parentCode ? `${row.siteCode} / ${row.parentCode}` : row.siteCode
  if ('projectCode' in row) return row.projectCode
  if ('customerCode' in row) return row.customerCode ?? t('organization.internalProject')
  return '—'
}
function isDefault(row: Row) { return 'systemDefault' in row && row.systemDefault }
function canManageMembers(row: Row) { return active.value === 'project' && (row.permissions?.includes('project.member.manage') ?? can('project.member.manage')) }
onMounted(load)
</script>

<template>
  <div>
    <PageHeader :title="$t('organization.title')" :subtitle="$t('organization.subtitle')">
      <template #actions><el-button :icon="Refresh" @click="load">{{ $t('organization.refresh') }}</el-button><el-button v-if="canCreate" type="primary" :icon="Plus" @click="openCreate">{{ $t('organization.create', { kind: kindName }) }}</el-button></template>
    </PageHeader>
    <div class="cd-panel">
      <el-tabs v-model="active">
        <el-tab-pane :label="$t('organization.tab.customer')" name="customer"/><el-tab-pane :label="$t('organization.tab.project')" name="project"/><el-tab-pane :label="$t('organization.tab.site')" name="site"/><el-tab-pane :label="$t('organization.tab.asset')" name="asset"/>
      </el-tabs>
      <el-table v-loading="loading" :data="rows">
        <el-table-column prop="name" :label="$t('common.name')" min-width="180"><template #default="{ row }"><strong>{{ row.name }}</strong><div class="cd-muted">{{ row.code }}</div></template></el-table-column>
        <el-table-column v-if="active !== 'customer'" :label="$t('organization.affiliation')" min-width="180"><template #default="{ row }">{{ relation(row) }}</template></el-table-column>
        <el-table-column v-if="active === 'site'" prop="timezone" :label="$t('organization.timezone')" width="150"/>
        <el-table-column v-if="active === 'asset'" prop="type" :label="$t('organization.type')" width="140"><template #default="{ row }">{{ row.type || '—' }}</template></el-table-column>
        <el-table-column :label="$t('organization.status')" width="110"><template #default="{ row }"><el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'">{{ row.status === 'ACTIVE' ? $t('common.enabled') : $t('common.disabled') }}</el-tag></template></el-table-column>
        <el-table-column v-if="active === 'project' || active === 'site'" :label="$t('organization.defaultTag')" width="90"><template #default="{ row }">{{ isDefault(row) ? $t('common.yes') : '—' }}</template></el-table-column>
        <el-table-column v-if="canWrite || (active === 'project' && can('project.member.manage'))" :label="$t('common.actions')" width="220" fixed="right"><template #default="{ row }"><el-button v-if="rowCan(row)" link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button><el-button v-if="canManageMembers(row)" link type="primary" @click="memberProject = row as ProjectView; membersDialog = true">{{ $t('organization.members') }}</el-button><el-button v-if="rowCan(row) && !isDefault(row)" link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button></template></el-table-column>
        <template #empty><el-empty :description="$t('organization.empty', { kind: kindPlural })"><el-button v-if="canCreate" type="primary" @click="openCreate">{{ $t('organization.create', { kind: kindName }) }}</el-button></el-empty></template>
      </el-table>
    </div>
    <el-dialog v-model="dialog" :title="$t(editing ? 'organization.edit' : 'organization.create', { kind: kindName })" width="520px">
      <el-form :label-width="locale === 'en' ? '110px' : '90px'">
        <el-form-item :label="$t('organization.code')" required><el-input v-model="form.code" :disabled="!!editing" :placeholder="$t('organization.codePlaceholder')"/></el-form-item>
        <el-form-item :label="$t('common.name')" required><el-input v-model="form.name"/></el-form-item>
        <el-form-item v-if="active === 'project'" :label="$t('organization.customer')"><el-select v-model="form.customerCode" clearable :placeholder="$t('organization.internalProject')"><el-option v-for="x in customers" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
        <el-form-item v-if="active === 'site'" :label="$t('organization.project')" required><el-select v-model="form.projectCode"><el-option v-for="x in projects" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
        <el-form-item v-if="active === 'site'" :label="$t('organization.timezone')" required><el-input v-model="form.timezone"/></el-form-item>
        <el-form-item v-if="active === 'asset'" :label="$t('organization.site')" required><el-select v-model="form.siteCode"><el-option v-for="x in sites" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
        <el-form-item v-if="active === 'asset'" :label="$t('organization.parentAsset')"><el-select v-model="form.parentCode" clearable><el-option v-for="x in assets.filter(a => a.code !== editing?.code && a.siteCode === form.siteCode)" :key="x.code" :label="x.name" :value="x.code"/></el-select></el-form-item>
        <el-form-item v-if="active === 'asset'" :label="$t('organization.type')"><el-input v-model="form.type"/></el-form-item>
        <el-form-item :label="$t('organization.status')"><el-radio-group v-model="form.status"><el-radio value="ACTIVE">{{ $t('common.enabled') }}</el-radio><el-radio value="DISABLED">{{ $t('common.disabled') }}</el-radio></el-radio-group></el-form-item>
      </el-form>
      <template #footer><el-button @click="dialog = false">{{ $t('common.cancel') }}</el-button><el-button type="primary" :loading="saving" @click="save">{{ $t('common.save') }}</el-button></template>
    </el-dialog>
    <ProjectMembersDialog v-if="memberProject" v-model="membersDialog" :project-code="memberProject.code" :project-name="memberProject.name" />
  </div>
</template>

<style scoped>

.el-select{width:100%}
</style>

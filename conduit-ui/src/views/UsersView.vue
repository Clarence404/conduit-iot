<script setup lang="ts">
/**
 * 用户管理（租户管理员与代入的平台管理员）：筛选栏（关键字、角色、状态）+ 服务端分页（useTable，默认每页 10 条）；
 * 角色、状态与「待改密码」用标签。操作列：编辑（显示名称与角色）、重置密码、禁用/启用、删除；自己那一行不显示禁用与删除
 * （代入的平台管理员不是本租户用户，没有「自己」那一行）。新建用户须设置初始密码，对方首次登录时修改。
 * 首次加载显示骨架屏，加载失败时可重试；「最后一个管理员」等保护规则由服务端返回 409 并提示。
 */
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { userApi } from '@/api/users'
import { problemMessage } from '@/api/errors'
import type { AccountStatus, TenantRole, TenantUserView } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { usePermission } from '@/composables/usePermission'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { roleLabel, statusLabel } from '@/utils/permissions'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import UserFormDialog from '@/components/UserFormDialog.vue'
import ResetPasswordDialog from '@/components/ResetPasswordDialog.vue'
import AuthorizationDialog from '@/components/AuthorizationDialog.vue'
import RoleManagementDialog from '@/components/RoleManagementDialog.vue'
import InvitationManagementDialog from '@/components/InvitationManagementDialog.vue'

const auth = useAuthStore()
const { isImpersonating, can } = usePermission()
const authorizationVisible = ref(false)
const rolesVisible = ref(false)
const invitationsVisible = ref(false)
const authorizing = ref('')

const filters = reactive({ keyword: '', role: '' as '' | TenantRole, status: '' as '' | AccountStatus })
/** 已应用的筛选（点查询/回车时才从输入框复制），翻页与刷新都以它为准 */
const applied = ref({ ...filters })

const { items, total, page, size, loading, loaded, failed, load, search: searchTable, onSizeChange, onPageChange } =
  useTable<TenantUserView>((p, s) =>
    userApi.list({
      keyword: applied.value.keyword.trim() || undefined,
      role: applied.value.role || undefined,
      status: applied.value.status || undefined,
      page: p,
      size: s,
    }),
  )

const formVisible = ref(false)
const editing = ref<TenantUserView | null>(null)
const resetVisible = ref(false)
const resetting = ref<TenantUserView | null>(null)
const busy = ref(new Set<string>())

/** 应用筛选并回到第 1 页 */
function search() {
  applied.value = { ...filters }
  void searchTable()
}

/** 清空筛选并回到第 1 页 */
function reset() {
  filters.keyword = ''
  filters.role = ''
  filters.status = ''
  search()
}

/** 是否是当前登录用户自己（代入的平台管理员没有「自己」） */
function isSelf(row: TenantUserView): boolean {
  return !isImpersonating.value && row.username === auth.user?.username
}

/** 打开新建对话框 */
function openCreate() {
  editing.value = null
  formVisible.value = true
}

/** 打开编辑对话框 */
function openEdit(row: TenantUserView) {
  editing.value = row
  formVisible.value = true
}

/** 新建或编辑成功：提示并刷新当前页 */
function onSaved() {
  ElMessage.success(t('common.saved'))
  void load()
}

/** 打开重置密码对话框 */
function openReset(row: TenantUserView) {
  resetting.value = row
  resetVisible.value = true
}

/** 重置所选用户的密码（由 ResetPasswordDialog 调用；失败时异常交给对话框显示），成功后刷新以显示「待改密码」 */
async function savePassword(password: string) {
  if (!resetting.value) return
  await userApi.resetPassword(resetting.value.username, password)
  await load()
}

/** 禁用（先确认）或启用用户，成功后刷新当前页 */
async function toggleStatus(row: TenantUserView) {
  const disabling = row.status === 'ACTIVE'
  if (disabling) {
    try {
      await confirmAction(t('userAdmin.disableConfirm', { name: row.username }), t('userAdmin.disableTitle'), { type: 'warning' })
    } catch {
      return
    }
  }
  busy.value.add(row.username)
  try {
    await (disabling ? userApi.disable(row.username) : userApi.enable(row.username))
    ElMessage.success(t(disabling ? 'userAdmin.disabledDone' : 'userAdmin.enabledDone'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value.delete(row.username)
  }
}

/** 删除用户（先确认），成功后刷新（删掉当前页最后一条时 useTable 自动退到上一页） */
async function remove(row: TenantUserView) {
  try {
    await confirmAction(t('userAdmin.deleteConfirm', { name: row.username }), t('userAdmin.deleteTitle'), { type: 'warning' })
  } catch {
    return
  }
  try {
    await userApi.remove(row.username)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

onMounted(() => {
  void load()
})
</script>

<template>
  <div>
    <PageHeader :title="$t('userAdmin.title')" :subtitle="$t('userAdmin.subtitle')">
      <template #actions>
        <el-button v-if="can('role.manage', true)" @click="rolesVisible = true">{{ $t('userAdmin.roleManagement') }}</el-button>
        <el-button v-if="can('member.manage', true)" @click="invitationsVisible = true">{{ $t('userAdmin.invite') }}</el-button>
        <el-button type="primary" :icon="Plus" @click="openCreate">{{ $t('userAdmin.create') }}</el-button>
      </template>
    </PageHeader>
    <InvitationManagementDialog v-model="invitationsVisible" />

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item :label="$t('userAdmin.keyword')">
          <el-input v-model="filters.keyword" :placeholder="$t('userAdmin.keywordPlaceholder')" clearable />
        </el-form-item>
        <el-form-item :label="$t('userAdmin.role')">
          <el-select v-model="filters.role" :placeholder="$t('common.all')" clearable class="filter-select">
            <el-option :label="roleLabel('TENANT_ADMIN')" value="TENANT_ADMIN" />
            <el-option :label="roleLabel('TENANT_VIEWER')" value="TENANT_VIEWER" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('common.status')">
          <el-select v-model="filters.status" :placeholder="$t('common.all')" clearable class="filter-select">
            <el-option :label="$t('common.enabled')" value="ACTIVE" />
            <el-option :label="$t('common.disabled')" value="DISABLED" />
          </el-select>
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items">
          <el-table-column :label="$t('userAdmin.username')" min-width="180">
            <template #default="{ row }">
              {{ row.username }}
              <div v-if="row.displayName" class="cd-muted">{{ row.displayName }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('userAdmin.alarmEmail')" min-width="200" show-overflow-tooltip>
            <template #default="{ row }">
              <span v-if="row.email">{{ row.email }}</span>
              <span v-else class="cd-muted">{{ $t('userAdmin.notFilled') }}</span>
              <div v-if="row.email && row.alarmEmailEnabled === false" class="cd-muted">{{ $t('userAdmin.alarmEmailOff') }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('userAdmin.compatRole')" width="140">
            <template #default="{ row }">
              <el-tag :type="row.role === 'TENANT_ADMIN' ? 'primary' : 'info'" size="small">{{ roleLabel(row.role) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" width="100">
            <template #default="{ row }">
              <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small">{{ statusLabel(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('userAdmin.passwordColumn')" width="140">
            <template #default="{ row }">
              <el-tag v-if="row.mustChangePassword" type="warning" size="small">{{ $t('userAdmin.pendingPassword') }}</el-tag>
              <template v-else>{{ $t('userAdmin.passwordSet') }}</template>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.createdAt')" width="180">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" width="360" fixed="right">
            <template #default="{ row }">
              <el-button v-if="can('role.manage', true)" link type="primary" @click="authorizing = row.username; authorizationVisible = true">{{ $t('userAdmin.permissions') }}</el-button>
              <el-button link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button>
              <el-button link type="primary" @click="openReset(row)">{{ $t('userAdmin.resetPassword') }}</el-button>
              <template v-if="!isSelf(row)">
                <el-button
                  link
                  :type="row.status === 'ACTIVE' ? 'warning' : 'success'"
                  :loading="busy.has(row.username)"
                  @click="toggleStatus(row)"
                >
                  {{ $t(row.status === 'ACTIVE' ? 'userAdmin.disable' : 'userAdmin.enable') }}
                </el-button>
                <el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
              </template>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else-if="applied.keyword || applied.role || applied.status" :description="$t('userAdmin.emptyFiltered')">
              <el-button @click="reset">{{ $t('userAdmin.resetFilters') }}</el-button>
            </el-empty>
            <el-empty v-else :description="$t('userAdmin.emptyNone')">
              <el-button type="primary" @click="openCreate">{{ $t('userAdmin.create') }}</el-button>
            </el-empty>
          </template>
        </el-table>

        <el-pagination
          v-model:current-page="page"
          v-model:page-size="size"
          class="cd-pager"
          layout="total, sizes, prev, pager, next"
          :page-sizes="PAGE_SIZES"
          :total="total"
          @current-change="onPageChange"
          @size-change="onSizeChange"
        />
      </template>
    </div>

    <UserFormDialog
      v-model="formVisible"
      :user="editing"
      :editing-self="editing !== null && isSelf(editing)"
      @saved="onSaved"
    />
    <ResetPasswordDialog v-model="resetVisible" :username="resetting?.username ?? ''" :save="savePassword" />
    <AuthorizationDialog v-model="authorizationVisible" :username="authorizing" />
    <RoleManagementDialog v-model="rolesVisible" />
  </div>
</template>

<style scoped>
.filter-select {
  width: 130px;
}
</style>

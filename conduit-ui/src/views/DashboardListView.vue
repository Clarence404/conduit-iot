<script setup lang="ts">
/**
 * 仪表盘列表（V0.6-A spec 5.4～5.6，菜单「概览 → 仪表盘」）：名称、范围、组件数、更新人、更新时间与操作（打开 / 大屏 / 复制 / 删除）；
 * 按名称搜索，useTable 服务端分页，默认每页 10 条。
 * 「新建」按 dashboard.manage 显示（对话框填名称、说明、范围），创建后进入该仪表盘的编辑模式（?edit=1）；范围可选「全租户」只给
 * 租户级持有 dashboard.manage 的身份（shadow 模式为租户管理员），只在项目 / 站点持有的必须选一个项目或站点；
 * 复制、删除按行级 permissions（enforce）显示，shadow 模式（permissions 为 null）按角色；只读身份隐藏而不是禁用。
 * 没有仪表盘时空状态引导新建。需要 dashboard.read 才能进入（路由 requires）。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { dashboardApi, type DashboardScopeView, type DashboardView } from '@/api/dashboards'
import { problemMessage } from '@/api/errors'
import type { OrgRef } from '@/api/types'
import { useAuthStore } from '@/stores/auth'
import { useTable } from '@/composables/useTable'
import { canManage, hasPermission } from '@/utils/permissions'
import { dashboardScopeInput } from '@/utils/orgScope'
import { PAGE_SIZES } from '@/utils/pagination'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'

const router = useRouter()
const auth = useAuthStore()

/** 筛选栏正在编辑的关键字；点「查询」才生效 */
const keyword = ref('')
let applied = ''

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<DashboardView>((p, s) =>
  dashboardApi.list({ keyword: applied || undefined, page: p, size: s }),
)

function search(): Promise<void> {
  applied = keyword.value.trim()
  page.value = 1
  return load()
}

function reset(): Promise<void> {
  keyword.value = ''
  return search()
}

/** 能否新建：有 dashboard.manage（任一范围） */
function canCreate(): boolean {
  return canManage(auth.user, 'dashboard.manage')
}

/** 能否管理某个仪表盘：enforce 下看行级 permissions，shadow 下按角色 */
function canManageRow(row: Pick<DashboardView, 'permissions'>): boolean {
  return row.permissions ? row.permissions.includes('dashboard.manage') : canManage(auth.user, 'dashboard.manage')
}

/** 范围文案：全租户 / 项目：名称 / 站点：名称 */
function scopeLabel(s: DashboardScopeView): string {
  if (s.type === 'TENANT') return '全租户'
  return `${s.type === 'PROJECT' ? '项目' : '站点'}：${s.name ?? s.code ?? ''}`
}

function open(row: DashboardView) {
  void router.push({ name: 'dashboard-view', params: { id: row.id } })
}

/** 以大屏模式打开（全屏、强制深色，见 DashboardScreenView） */
function openScreen(row: DashboardView) {
  void router.push({ name: 'dashboard-screen', params: { id: row.id } })
}

/** 复制（名称由服务端取「原名 副本」并去重），成功后刷新列表 */
async function copy(row: DashboardView) {
  try {
    const created = await dashboardApi.copy(row.id)
    ElMessage.success(`已复制为「${created.name}」`)
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 删除（确认后），成功后刷新列表 */
async function remove(row: DashboardView) {
  try {
    await ElMessageBox.confirm(`删除仪表盘「${row.name}」？删除后不可恢复。`, '删除仪表盘', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
  } catch {
    return
  }
  try {
    await dashboardApi.remove(row.id)
    ElMessage.success('已删除')
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/* ---------- 新建 ---------- */

const createVisible = ref(false)
const creating = ref(false)
const form = reactive<{ name: string; description: string; scope: OrgRef | null }>({ name: '', description: '', scope: { type: 'TENANT' } })
const formError = ref('')

/** 能否建全租户仪表盘：租户级 dashboard.manage（shadow 模式为租户管理员） */
const canCreateTenantWide = computed(() => hasPermission(auth.user, 'dashboard.manage', true))

function openCreate() {
  form.name = ''
  form.description = ''
  form.scope = canCreateTenantWide.value ? { type: 'TENANT' } : null
  formError.value = ''
  createVisible.value = true
}

/** 提交新建：名称 1～64 字、说明 ≤ 256 字、范围必选（全租户须租户级权限）；成功后进入编辑模式 */
async function submitCreate(): Promise<void> {
  const name = form.name.trim()
  const description = form.description.trim()
  if (!name || [...name].length > 64) {
    formError.value = '名称须为 1～64 字'
    return
  }
  if ([...description].length > 256) {
    formError.value = '说明不能超过 256 字'
    return
  }
  if (!form.scope || (form.scope.type === 'TENANT' && !canCreateTenantWide.value)) {
    formError.value = '请选择项目或站点'
    return
  }
  formError.value = ''
  creating.value = true
  try {
    const created = await dashboardApi.create({ name, description: description || null, scope: dashboardScopeInput(form.scope) })
    createVisible.value = false
    ElMessage.success('已创建')
    await router.push({ name: 'dashboard-view', params: { id: created.id }, query: { edit: '1' } })
  } catch (e) {
    formError.value = problemMessage(e)
  } finally {
    creating.value = false
  }
}

onMounted(() => void load())

defineExpose({ form, submitCreate })
</script>

<template>
  <div>
    <PageHeader title="仪表盘" subtitle="把设备数值、曲线、状态与告警放到一张看板上，按看板设置的间隔自动刷新。">
      <template #actions>
        <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
        <el-button v-if="canCreate()" data-test="create" type="primary" :icon="Plus" @click="openCreate">新建仪表盘</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item label="名称">
          <el-input v-model="keyword" clearable placeholder="按名称搜索" class="filter-input" />
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column label="名称" min-width="200">
            <template #default="{ row }">
              <router-link :to="{ name: 'dashboard-view', params: { id: row.id } }">{{ row.name }}</router-link>
              <div v-if="row.description" class="cd-muted desc">{{ row.description }}</div>
            </template>
          </el-table-column>
          <el-table-column label="范围" min-width="140">
            <template #default="{ row }">{{ scopeLabel(row.scope) }}</template>
          </el-table-column>
          <el-table-column label="组件数" width="80" prop="widgetCount" />
          <el-table-column label="更新人" width="110" prop="updatedByName" />
          <el-table-column label="更新时间" width="120">
            <template #default="{ row }"><RelativeTime :value="row.updatedAt" /></template>
          </el-table-column>
          <el-table-column label="操作" width="210">
            <template #default="{ row }">
              <el-button data-test="open" link type="primary" @click="open(row)">打开</el-button>
              <el-button data-test="screen" link type="primary" @click="openScreen(row)">大屏</el-button>
              <template v-if="canManageRow(row)">
                <el-button data-test="copy" link type="primary" @click="copy(row)">复制</el-button>
                <el-button data-test="delete" link type="danger" @click="remove(row)">删除</el-button>
              </template>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" description="加载失败，点击重试">
              <el-button type="primary" @click="load">重试</el-button>
            </el-empty>
            <el-empty v-else description="还没有仪表盘">
              <el-button v-if="canCreate()" data-test="empty-create" type="primary" @click="openCreate">新建仪表盘</el-button>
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

    <el-dialog v-model="createVisible" title="新建仪表盘" width="480px" append-to-body>
      <el-form label-width="64px" @submit.prevent="submitCreate">
        <el-form-item label="名称" required>
          <el-input v-model="form.name" maxlength="64" show-word-limit placeholder="如：电站总览" data-test="create-name" />
        </el-form-item>
        <el-form-item label="说明">
          <el-input v-model="form.description" type="textarea" :rows="2" maxlength="256" show-word-limit />
        </el-form-item>
        <el-form-item label="范围">
          <OrgTreeSelect
            v-model="form.scope"
            :levels="['PROJECT', 'SITE']"
            :allow-tenant="canCreateTenantWide"
            :placeholder="canCreateTenantWide ? '全租户' : '选择项目或站点'"
          />
          <div class="cd-muted hint">决定谁能看到这个仪表盘；组件里的数据仍按查看者自己的设备权限显示。</div>
        </el-form-item>
        <el-alert v-if="formError" :title="formError" type="error" :closable="false" show-icon />
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" data-test="create-submit" @click="submitCreate">创建并编辑</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.filter-input {
  width: 200px;
}
.desc {
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.hint {
  font-size: 12px;
  line-height: 1.5;
}
</style>

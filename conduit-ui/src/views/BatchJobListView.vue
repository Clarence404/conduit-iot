<script setup lang="ts">
/**
 * 批量任务列表（V0.4-A3 spec 8.2，菜单「设备管理 → 批量任务」）：名称、类型、产品、状态标签（暂停时带原因）、
 * 分色进度条、创建人、创建时间与操作（暂停 / 继续 / 取消、详情）。可按状态、类型筛选；useTable 服务端分页，默认每页 10 条。
 * 写操作按任务行上的权限（细粒度授权）或用户权限显示，只读身份隐藏而不是禁用；没有任务时引导新建。
 */
import { onMounted, reactive } from 'vue'
import { useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { Plus, Refresh } from '@element-plus/icons-vue'
import { batchJobApi, type BatchJobFilter } from '@/api/batchJobs'
import type { BatchJobState, BatchJobType, BatchJobView } from '@/api/types'
import { JOB_STATE_OPTIONS, JOB_TYPE_LABELS, canResume, jobStateMeta } from '@/utils/batchJob'
import { PAGE_SIZES } from '@/utils/pagination'
import { canManageBatch } from '@/utils/permissions'
import { useAuthStore } from '@/stores/auth'
import { useTable } from '@/composables/useTable'
import { useBatchJobActions } from '@/composables/useBatchJobActions'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import BatchProgress from '@/components/BatchProgress.vue'

const router = useRouter()
const { locale } = useI18n()
const auth = useAuthStore()
const { canControl, pause, resume, cancel } = useBatchJobActions()

/** 筛选栏正在编辑的条件；点「查询」才生效 */
const filters = reactive<{ state: BatchJobState | ''; type: BatchJobType | '' }>({ state: '', type: '' })
/** 已应用的条件：翻页与刷新沿用它，不受未提交的编辑影响 */
let applied: BatchJobFilter = {}

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<BatchJobView>(
  (p, s) => batchJobApi.list(p, s, applied),
)

/** 把筛选栏的条件应用到列表并回到第 1 页 */
function search(): Promise<void> {
  applied = {}
  if (filters.state) applied.state = filters.state
  if (filters.type) applied.type = filters.type
  page.value = 1
  return load()
}

/** 清空筛选并重新查询 */
function reset() {
  filters.state = ''
  filters.type = ''
  return search()
}

/** 执行一个控制操作；成功后刷新当前页 */
async function control(action: (job: BatchJobView) => Promise<BatchJobView | null>, row: BatchJobView) {
  if (await action(row)) await load()
}

function openCreate() {
  void router.push({ name: 'batch-job-create' })
}

onMounted(() => void load())

defineExpose({ filters, search })
</script>

<template>
  <div>
    <PageHeader :title="$t('batch.list.title')" :subtitle="$t('batch.list.subtitle')">
      <template #actions>
        <el-button :icon="Refresh" :loading="loading" @click="load">{{ $t('common.refresh') }}</el-button>
        <el-button v-if="canManageBatch(auth.user)" data-test="create" type="primary" :icon="Plus" @click="openCreate">{{ $t('batch.list.create') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item :label="$t('common.status')">
          <el-select v-model="filters.state" clearable :placeholder="$t('common.all')" class="filter-select">
            <el-option v-for="o in JOB_STATE_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item :label="$t('batch.list.type')">
          <el-select v-model="filters.type" clearable :placeholder="$t('common.all')" class="filter-select">
            <el-option v-for="(label, value) in JOB_TYPE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column :label="$t('common.name')" min-width="220">
            <template #default="{ row }">
              <router-link :to="{ name: 'batch-job-detail', params: { id: row.id } }">{{ row.name }}</router-link>
              <div v-if="row.impersonated" class="cd-muted">{{ $t('batch.list.impersonated') }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('batch.list.type')" :width="locale === 'en' ? 150 : 100">
            <template #default="{ row }">{{ JOB_TYPE_LABELS[row.type as BatchJobType] ?? row.type }}</template>
          </el-table-column>
          <el-table-column :label="$t('batch.list.product')" min-width="130">
            <template #default="{ row }">{{ row.productName ?? row.productKey }}</template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" :width="locale === 'en' ? 250 : 170">
            <template #default="{ row }">
              <el-tag data-test="state-tag" :type="jobStateMeta(row.state, row.pauseReason).tagType" disable-transitions>
                {{ jobStateMeta(row.state, row.pauseReason).label }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('batch.list.progress')" min-width="170">
            <template #default="{ row }"><BatchProgress :counts="row.counts" /></template>
          </el-table-column>
          <el-table-column :label="$t('batch.list.createdBy')" width="110">
            <template #default="{ row }">{{ row.createdByName ?? '—' }}</template>
          </el-table-column>
          <el-table-column :label="$t('common.createdAt')" width="120">
            <template #default="{ row }"><RelativeTime :value="row.createdAt" /></template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" :width="locale === 'en' ? 230 : 210" fixed="right">
            <template #default="{ row }">
              <template v-if="canControl(row)">
                <el-button v-if="row.state === 'RUNNING'" data-test="pause" link type="primary" @click="control(pause, row)">{{ $t('batch.action.pause') }}</el-button>
                <el-button v-if="canResume(row)" data-test="resume" link type="primary" @click="control(resume, row)">{{ $t('batch.action.resume') }}</el-button>
                <el-button v-if="row.state === 'RUNNING' || row.state === 'PAUSED'" data-test="cancel" link type="danger" @click="control(cancel, row)">{{ $t('batch.action.cancel') }}</el-button>
              </template>
              <el-button data-test="detail" link type="primary" @click="router.push({ name: 'batch-job-detail', params: { id: row.id } })">{{ $t('common.detail') }}</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="$t('batch.list.empty')">
              <el-button v-if="canManageBatch(auth.user)" data-test="empty-create" type="primary" @click="openCreate">{{ $t('batch.list.create') }}</el-button>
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
  </div>
</template>

<style scoped>
.filter-select {
  width: 140px;
}
</style>

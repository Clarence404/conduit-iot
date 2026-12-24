<script setup lang="ts">
/**
 * 产品物模型「服务」子标签：列出产品的服务定义（一次取回，前端分页，useTable 默认每页 10 条），
 * 可写身份（canWrite，即 product.manage）可新增、编辑、删除（ServiceDialog）；只读身份隐藏这些按钮。
 * 首次加载显示骨架屏；加载失败显示可重试的空状态；没有服务时引导新增。只在子标签激活时挂载，挂载即加载。
 */
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { serviceApi } from '@/api/services'
import { problemMessage } from '@/api/errors'
import type { ServiceParam, ServiceView } from '@/api/types'
import { dataTypeLabel, formatRange } from '@/utils/thingModel'
import { PAGE_SIZES, pageSlice } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import ServiceDialog from './ServiceDialog.vue'

const props = defineProps<{ productKey: string; canWrite: boolean }>()

const services = ref<ServiceView[]>([])
const fetching = ref(false)
const loadedOnce = ref(false)
const failed = ref(false)
const dialogVisible = ref(false)
const editing = ref<ServiceView | null>(null)

const { items, total, page, size, load: loadPage, onSizeChange, onPageChange } = useTable<ServiceView>((p, s) =>
  Promise.resolve({ items: pageSlice(services.value, p, s), total: services.value.length, page: p, size: s }),
)

/** 取回全部服务再按当前页切片；失败时置 failed，表格空态改为「加载失败，点击重试」 */
async function load() {
  fetching.value = true
  failed.value = false
  try {
    services.value = await serviceApi.list(props.productKey)
    await loadPage()
  } catch (e) {
    failed.value = true
    ElMessage.error(problemMessage(e))
  } finally {
    fetching.value = false
    loadedOnce.value = true
  }
}

/** 参数摘要，如「open 布尔、percent 整数 0 ~ 100 %」；没有参数为「无」 */
function paramsSummary(params: ServiceParam[]): string {
  if (params.length === 0) return t('product.service.none')
  return params
    .map((p) => {
      const range = p.min !== null || p.max !== null ? ` ${formatRange(p.min, p.max)}` : ''
      const unit = p.unit ? ` ${p.unit}` : ''
      return `${p.identifier} ${dataTypeLabel(p.dataType)}${range}${unit}${p.required ? '' : t('product.service.optional')}`
    })
    .join(t('product.service.separator'))
}

function openCreate() {
  editing.value = null
  dialogVisible.value = true
}

function openEdit(row: ServiceView) {
  editing.value = row
  dialogVisible.value = true
}

/** 删除服务：先确认（已下发的指令记录保留）再请求，成功后刷新列表 */
async function remove(row: ServiceView) {
  try {
    await confirmAction(
      t('product.service.deleteConfirm', { name: row.name, identifier: row.identifier }),
      t('product.service.deleteTitle'),
      { type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await serviceApi.remove(props.productKey, row.identifier)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="toolbar">
      <span class="cd-muted">{{ $t('product.service.count', { count: services.length }, services.length) }}</span>
      <el-button v-if="canWrite" type="primary" @click="openCreate">{{ $t('product.service.add') }}</el-button>
    </div>
    <el-skeleton v-if="!loadedOnce" :rows="4" animated />
    <template v-else>
      <el-table v-loading="fetching" :data="items">
        <el-table-column prop="identifier" :label="$t('product.property.identifier')" width="160" />
        <el-table-column prop="name" :label="$t('common.name')" min-width="120" />
        <el-table-column :label="$t('product.service.inputParams')" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ paramsSummary(row.inputParams) }}</template>
        </el-table-column>
        <el-table-column :label="$t('product.service.timeout')" width="90">
          <template #default="{ row }">{{ $t('product.service.seconds', { n: row.timeoutSeconds }) }}</template>
        </el-table-column>
        <el-table-column :label="$t('common.description')" min-width="160" show-overflow-tooltip>
          <template #default="{ row }">{{ row.description ?? '—' }}</template>
        </el-table-column>
        <el-table-column v-if="canWrite" :label="$t('common.actions')" width="140">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button>
            <el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="canWrite ? $t('product.service.emptyWritable') : $t('product.service.empty')">
            <el-button v-if="canWrite" type="primary" @click="openCreate">{{ $t('product.service.add') }}</el-button>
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
    <ServiceDialog v-model="dialogVisible" :product-key="productKey" :service="editing" @saved="load" />
  </div>
</template>

<style scoped>
.toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-2);
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--cd-space-3);
}
</style>

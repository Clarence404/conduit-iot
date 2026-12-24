<script setup lang="ts">
/**
 * API 密钥调用记录抽屉（V0.7-A spec 8、11）：时间、方法、路径、状态（2xx 成功色、4xx 警告色、5xx 危险色标签）、耗时、IP，
 * 按状态类别（2xx / 4xx / 5xx）筛选，useTable 服务端分页、每页 20 条。打开或换密钥时从第 1 页、全部状态重新加载。
 * source 决定走「我的密钥」「本租户密钥」还是「平台密钥」的接口。加载失败时提示并在表格内显示apiKeyErrorMessage 给出的文案与「重试」。
 */
import { computed, ref, watch } from 'vue'
import { listMyApiKeyCalls, listTenantApiKeyCalls, type ApiCall, type ApiCallStatusClass, type ApiKey } from '@/api/apiKeys'
import { listPlatformApiKeyCalls } from '@/api/platformApiKeys'
import { useTable } from '@/composables/useTable'
import { apiKeyErrorMessage } from '@/utils/apiKeyErrors'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { t } from '@/i18n'

const props = defineProps<{ modelValue: boolean; apiKey: ApiKey | null; source: 'mine' | 'tenant' | 'platform' }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

/** 调用记录每页条数 */
const CALLS_PAGE_SIZE = 20

/** 状态筛选（空 = 全部） */
const status = ref<ApiCallStatusClass | ''>('')
/** 最近一次加载失败的文案 */
const errorText = ref('')

const { items, total, page, size, loading, failed, load, search, onSizeChange, onPageChange } = useTable<ApiCall>(
  (p, s) => {
    const id = props.apiKey?.id
    if (id === undefined) return Promise.resolve({ items: [], total: 0, page: 1, size: s })
    const query = status.value ? { status: status.value, page: p, size: s } : { page: p, size: s }
    if (props.source === 'platform') return listPlatformApiKeyCalls(id, query)
    return props.source === 'tenant' ? listTenantApiKeyCalls(id, query) : listMyApiKeyCalls(id, query)
  },
  { errorMessage: (e) => (errorText.value = apiKeyErrorMessage(e)) },
)
size.value = CALLS_PAGE_SIZE

/** 抽屉标题带密钥名称 */
const title = computed(() => (props.apiKey ? t('apiKey.callsTitle', { name: props.apiKey.name }) : t('apiKey.calls')))

/** 打开或换密钥：清筛选、回到第 1 页加载 */
watch(
  () => [props.modelValue, props.apiKey?.id] as const,
  ([open]) => {
    if (!open || !props.apiKey) return
    status.value = ''
    size.value = CALLS_PAGE_SIZE
    void search()
  },
  { immediate: true },
)

/**
 * 状态标签颜色：2xx 成功、4xx 警告、5xx 危险，其他（如 3xx）为信息色。
 * @param code HTTP 状态码
 */
function statusType(code: number): 'success' | 'warning' | 'danger' | 'info' {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400 && code < 500) return 'warning'
  if (code >= 500) return 'danger'
  return 'info'
}

defineExpose({ status, search })
</script>

<template>
  <el-drawer :model-value="modelValue" :title="title" size="760px" @update:model-value="(v: boolean) => emit('update:modelValue', v)">
    <div class="toolbar">
      <el-select v-model="status" data-test="call-status-filter" :placeholder="$t('apiKey.allStatus')" clearable class="status-select" @change="search">
        <el-option :label="$t('apiKey.status2xx')" value="2xx" />
        <el-option :label="$t('apiKey.status4xx')" value="4xx" />
        <el-option :label="$t('apiKey.status5xx')" value="5xx" />
      </el-select>
      <el-button :loading="loading" @click="load">{{ $t('common.refresh') }}</el-button>
    </div>
    <el-table v-loading="loading" :data="items" row-key="id">
      <el-table-column :label="$t('apiKey.time')" width="170">
        <template #default="{ row }">{{ formatDateTime(row.calledAt) }}</template>
      </el-table-column>
      <el-table-column :label="$t('apiKey.method')" prop="method" width="90" />
      <el-table-column :label="$t('apiKey.path')" min-width="220">
        <template #default="{ row }"><span class="mono">{{ row.path }}</span></template>
      </el-table-column>
      <el-table-column :label="$t('common.status')" width="80">
        <template #default="{ row }">
          <el-tag data-test="call-status" :type="statusType(row.status)" size="small" disable-transitions>{{ row.status }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column :label="$t('apiKey.duration')" width="100">
        <template #default="{ row }">{{ row.durationMs }} ms</template>
      </el-table-column>
      <el-table-column label="IP" width="130">
        <template #default="{ row }">{{ row.clientIp || '—' }}</template>
      </el-table-column>
      <template #empty>
        <el-empty v-if="failed" data-test="calls-error" :description="$t('apiKey.callsFailed', { error: errorText })">
          <el-button data-test="retry" type="primary" @click="load">{{ $t('common.retry') }}</el-button>
        </el-empty>
        <el-empty v-else :description="$t('apiKey.noCalls')" />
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
  </el-drawer>
</template>

<style scoped>
.toolbar {
  display: flex;
  gap: 8px;
  margin-bottom: var(--cd-space-3);
}
.status-select {
  width: 180px;
}
.mono {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
  word-break: break-all;
}
</style>

<script setup lang="ts">
/**
 * 平台密钥页（V0.7-A 补充，菜单「开放集成 → 平台密钥」，只有平台管理员本人可进）。
 * 供运维脚本调用平台接口的密钥：不能进入租户，有效期最长 90 天。所有平台管理员看到并可吊销同一份列表。
 * 列：名称、密钥（cdp_<keyId>_…）、访问级别、限流、创建人、最后使用、过期时间（7 天内到期为警示色并写剩余天数，已过期为红色）、状态、操作。
 * 创建对话框与调用记录抽屉和租户「API 密钥」页共用。每条失败路径都经 apiKeyErrorMessage 提示。
 */
import { onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Document, Plus, Refresh } from '@element-plus/icons-vue'
import type { ApiKey, ApiKeyStatus } from '@/api/apiKeys'
import { listPlatformApiKeys, revokePlatformApiKey, type PlatformApiKeyQuery } from '@/api/platformApiKeys'
import { useTable } from '@/composables/useTable'
import { apiKeyErrorMessage } from '@/utils/apiKeyErrors'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { t, useLocaleRef } from '@/i18n'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import ApiKeyCreateDialog from '@/components/apikey/ApiKeyCreateDialog.vue'
import ApiCallsDrawer from '@/components/apikey/ApiCallsDrawer.vue'

const router = useRouter()
const locale = useLocaleRef()

/** 剩余不超过这么多天即提示快到期 */
const EXPIRING_DAYS = 7
const DAY_MS = 24 * 60 * 60 * 1000
/** 容许浏览器时钟比服务器慢这么多：否则刚建的 7 天密钥会算成剩余 8 天 */
const CLOCK_SLACK_MS = 60 * 60 * 1000

/** 单把密钥可设的每秒请求数上限（取最近一次列表响应） */
const maxRateLimit = ref(50)
/** 筛选栏正在编辑的条件；点「查询」才生效 */
const filters = reactive<{ keyword: string; status: ApiKeyStatus | '' }>({ keyword: '', status: '' })
/** 已应用的筛选：翻页、刷新沿用它 */
let applied: Omit<PlatformApiKeyQuery, 'page' | 'size'> = {}

const table = useTable<ApiKey>(
  async (page, size) => {
    const res = await listPlatformApiKeys({ ...applied, page, size })
    maxRateLimit.value = res.maxRateLimit
    return res
  },
  { errorMessage: apiKeyErrorMessage },
)
const { items, total, page, size, loading, loaded, failed } = table

/** 应用筛选（空值不带）并回到第 1 页 */
function search(): Promise<void> {
  const keyword = filters.keyword.trim()
  applied = { ...(keyword && { keyword }), ...(filters.status && { status: filters.status }) }
  return table.search()
}

function reset(): Promise<void> {
  Object.assign(filters, { keyword: '', status: '' })
  return search()
}

/**
 * 快到期的剩余天数（向上取整）；已吊销、已过期或剩余超过 7 天时为 null。
 */
function expiringDays(row: ApiKey): number | null {
  if (row.status !== 'ACTIVE' || row.expired || !row.expiresAt) return null
  const days = Math.ceil((new Date(row.expiresAt).getTime() - Date.now() - CLOCK_SLACK_MS) / DAY_MS)
  return days <= EXPIRING_DAYS ? Math.max(1, days) : null
}

/** 吊销（确认后）；成功或失败都重新加载（失败可能是已被别的管理员吊销） */
async function revoke(row: ApiKey): Promise<void> {
  try {
    await confirmAction(t('platformKey.revokeConfirm', { name: row.name }), t('apiKey.revokeTitle'), {
      type: 'warning',
      confirmButtonText: t('apiKey.revoke'),
    })
  } catch {
    return
  }
  try {
    await revokePlatformApiKey(row.id)
    ElMessage.success(t('apiKey.revokedDone'))
  } catch (e) {
    ElMessage.error(apiKeyErrorMessage(e))
  }
  await table.load()
}

const createVisible = ref(false)
const callsVisible = ref(false)
const callsKey = ref<ApiKey | null>(null)

function openCalls(row: ApiKey): void {
  callsKey.value = row
  callsVisible.value = true
}

onMounted(() => void table.load())

defineExpose({ filters, search })
</script>

<template>
  <div>
    <PageHeader :title="$t('platformKey.title')" :subtitle="$t('platformKey.subtitle')">
      <template #actions>
        <el-button data-test="open-api-docs" :icon="Document" @click="router.push({ path: '/access', query: { tab: 'docs' } })">{{ $t('platformKey.docs') }}</el-button>
        <el-button :icon="Refresh" @click="table.load()">{{ $t('common.refresh') }}</el-button>
        <el-button data-test="create" type="primary" :icon="Plus" @click="createVisible = true">{{ $t('apiKey.create') }}</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item :label="$t('common.name')">
          <el-input v-model="filters.keyword" data-test="filter-keyword" clearable :placeholder="$t('apiKey.nameFilter')" class="filter-input" />
        </el-form-item>
        <el-form-item :label="$t('common.status')">
          <el-select v-model="filters.status" data-test="filter-status" clearable :placeholder="$t('common.all')" class="filter-select">
            <el-option :label="$t('apiKey.active')" value="ACTIVE" />
            <el-option :label="$t('apiKey.revoked')" value="REVOKED" />
          </el-select>
        </el-form-item>
      </FilterBar>
      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id">
          <el-table-column :label="$t('common.name')" prop="name" min-width="120" />
          <el-table-column :label="$t('apiKey.key')" min-width="180">
            <template #default="{ row }"><span data-test="masked" class="mono">cdp_{{ row.keyId }}_…</span></template>
          </el-table-column>
          <el-table-column :label="$t('apiKey.access')" width="100">
            <template #default="{ row }">
              <el-tag :type="row.access === 'READ_ONLY' ? 'info' : 'warning'" size="small" disable-transitions>
                {{ $t(row.access === 'READ_ONLY' ? 'apiKey.readOnly' : 'platformKey.full') }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('apiKey.rateLimit')" width="90">
            <template #default="{ row }">{{ $t('apiKey.rate', { n: row.rateLimit }) }}</template>
          </el-table-column>
          <el-table-column :label="$t('platformKey.createdBy')" prop="createdByName" width="100" show-overflow-tooltip />
          <el-table-column :label="$t('apiKey.lastUsed')" min-width="150">
            <template #default="{ row }">
              <RelativeTime :value="row.lastUsedAt" />
              <span v-if="row.lastUsedIp" class="cd-muted ip">{{ row.lastUsedIp }}</span>
            </template>
          </el-table-column>
          <el-table-column :label="$t('apiKey.expiresAt')" width="170">
            <template #default="{ row }">
              <span data-test="expires" :class="{ expired: row.expired, expiring: expiringDays(row) !== null }">
                {{ formatDateTime(row.expiresAt) }}<template v-if="row.expired">{{ $t('apiKey.expired') }}</template>
                <div v-if="expiringDays(row) !== null" data-test="expiring" class="remaining">{{ $t('platformKey.expiring', { n: expiringDays(row) }, expiringDays(row) ?? 1) }}</div>
              </span>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" width="85">
            <template #default="{ row }">
              <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" disable-transitions>
                {{ $t(row.status === 'ACTIVE' ? 'apiKey.active' : 'apiKey.revoked') }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" :width="locale === 'en' ? 170 : 150" fixed="right">
            <template #default="{ row }">
              <el-button data-test="calls" link type="primary" @click="openCalls(row)">{{ $t('apiKey.calls') }}</el-button>
              <el-button v-if="row.status === 'ACTIVE'" data-test="revoke" link type="danger" @click="revoke(row)">{{ $t('apiKey.revoke') }}</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" :description="$t('common.loadFailed')">
              <el-button type="primary" @click="table.load()">{{ $t('common.retry') }}</el-button>
            </el-empty>
            <el-empty v-else :description="$t('platformKey.empty')">
              <el-button type="primary" @click="createVisible = true">{{ $t('apiKey.create') }}</el-button>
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
          @current-change="table.onPageChange"
          @size-change="table.onSizeChange"
        />
      </template>
    </div>

    <ApiKeyCreateDialog v-model="createVisible" platform :max-rate-limit="maxRateLimit" @created="() => void table.search()" />
    <ApiCallsDrawer v-model="callsVisible" :api-key="callsKey" source="platform" />
  </div>
</template>

<style scoped>
.mono {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
}
.ip {
  margin-left: 6px;
  font-size: 12px;
}
.expired {
  color: var(--el-color-danger);
}
.expiring {
  color: var(--el-color-warning);
}
.remaining {
  font-size: 12px;
}
.filter-input {
  width: 180px;
}
.filter-select {
  width: 120px;
}
</style>

<script setup lang="ts">
/**
 * API 密钥页（V0.7-A spec 11，菜单「系统管理 → API 密钥」，所有租户用户可进；平台管理员与代入身份由路由规则挡在外面）。
 * 标签「我的密钥」（缺省）与「全部密钥」（租户级 apikey.manage 才显示），与 query tab 双向同步：当前标签由 ?tab 推出
 * （浏览器前进 / 后退改了 query 即切换标签），点标签以 replace 写回；无权时回落到我的密钥，并把残留的 ?tab=all 从地址中去掉。
 * 表格列：名称、密钥（cdk_<keyId>_… 等宽）、访问级别（只读 / 同用户权限）、限流（次/秒）、最后使用（相对时间 + IP）、
 * 过期时间（已过期红色）、状态（有效 / 已吊销）、操作（调用记录、吊销；已吊销的行不显示吊销）；「全部密钥」多「所属用户」列与
 * 名称 / 用户名 / 状态筛选、没有创建入口（创建永远是本人）。两个表格各用 useTable，默认每页 10 条。
 * 页头：「接入说明」（接入中心「系统接入」标签）、「调用示例」（展开 curl 示例与要点）、「下载 OpenAPI 文档」（axios Blob，保存为 conduit-openapi.json）、
 * 「在线文档」（接入中心「接口文档」标签）、「创建密钥」（只在我的密钥）。
 * 加载、吊销、下载的每条失败路径都经 apiKeyErrorMessage 提示（有错误码时为后端 detail，否则按网络 / 状态兜底），从不静默。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Document, Download, Guide, Plus, Refresh, Reading } from '@element-plus/icons-vue'
import {
  downloadOpenApi,
  listMyApiKeys,
  listTenantApiKeys,
  revokeMyApiKey,
  revokeTenantApiKey,
  type ApiKey,
  type ApiKeyStatus,
  type TenantApiKeyQuery,
} from '@/api/apiKeys'
import { useTable } from '@/composables/useTable'
import { usePermission } from '@/composables/usePermission'
import { apiKeyErrorMessage } from '@/utils/apiKeyErrors'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { displayNameOf } from '@/utils/permissions'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import ApiKeyCreateDialog from '@/components/apikey/ApiKeyCreateDialog.vue'
import ApiCallsDrawer from '@/components/apikey/ApiCallsDrawer.vue'

type Tab = 'mine' | 'all'

const route = useRoute()
const router = useRouter()
const { can } = usePermission()

/** 能否查看本租户全部密钥：租户级 apikey.manage（shadow 下为租户管理员） */
const canManageAll = computed(() => can('apikey.manage', true))

/**
 * 当前标签：由 query 推出（tab=all 且有权限时为全部密钥，否则我的密钥）；设置时以 replace 写回 query（我的密钥不带 tab），
 * 不产生历史记录（同设备详情）。
 */
const activeTab = computed<Tab>({
  get: () => (route.query.tab === 'all' && canManageAll.value ? 'all' : 'mine'),
  set: (tab) => {
    const query = { ...route.query }
    if (tab === 'all') query.tab = 'all'
    else delete query.tab
    void router.replace({ query })
  },
})

/** 单把密钥可设的每秒请求数上限（取最近一次列表响应，创建对话框用） */
const maxRateLimit = ref(1000)

/* ---------- 我的密钥 ---------- */

const mine = useTable<ApiKey>(
  async (p, s) => {
    const res = await listMyApiKeys(p, s)
    maxRateLimit.value = res.maxRateLimit
    return res
  },
  { errorMessage: apiKeyErrorMessage },
)
const { items: mineItems, total: mineTotal, page: minePage, size: mineSize, loading: mineLoading, loaded: mineLoaded, failed: mineFailed } = mine

/* ---------- 全部密钥 ---------- */

/** 全部密钥筛选栏正在编辑的条件；点「查询」才生效 */
const allFilters = reactive<{ keyword: string; username: string; status: ApiKeyStatus | '' }>({ keyword: '', username: '', status: '' })
/** 已应用的筛选：翻页、刷新沿用它 */
let allApplied: Omit<TenantApiKeyQuery, 'page' | 'size'> = {}

const all = useTable<ApiKey>(
  async (p, s) => {
    const res = await listTenantApiKeys({ ...allApplied, page: p, size: s })
    maxRateLimit.value = res.maxRateLimit
    return res
  },
  { errorMessage: apiKeyErrorMessage },
)
const { items: allItems, total: allTotal, page: allPage, size: allSize, loading: allLoading, loaded: allLoaded, failed: allFailed } = all

/** 应用全部密钥的筛选（空值不带）并回到第 1 页 */
function searchAll(): Promise<void> {
  const q: Omit<TenantApiKeyQuery, 'page' | 'size'> = {}
  const keyword = allFilters.keyword.trim()
  const username = allFilters.username.trim()
  if (keyword) q.keyword = keyword
  if (username) q.username = username
  if (allFilters.status) q.status = allFilters.status
  allApplied = q
  return all.search()
}

function resetAll(): Promise<void> {
  Object.assign(allFilters, { keyword: '', username: '', status: '' })
  return searchAll()
}

/** 当前标签的表格 */
function current() {
  return activeTab.value === 'all' ? all : mine
}

/** 标签变化（点击或前进 / 后退改了 query）：首次进入该标签时加载 */
watch(activeTab, () => {
  const table = current()
  if (!table.loaded.value) void table.load()
})

/** 没有查看全部密钥的权限却带着 ?tab=all（旧链接、权限被收回）：从地址中去掉，避免地址与显示的标签不一致 */
watch(
  () => route.query.tab === 'all' && !canManageAll.value,
  (stale) => {
    if (!stale) return
    const query = { ...route.query }
    delete query.tab
    void router.replace({ query })
  },
  { immediate: true },
)

/* ---------- 行操作 ---------- */

/**
 * 吊销（确认后）：我的密钥走本人接口，全部密钥走租户接口；成功或失败都重新加载（失败可能是已被别人吊销）。
 */
async function revoke(row: ApiKey): Promise<void> {
  try {
    await confirmAction(t('apiKey.revokeConfirm', { name: row.name }), t('apiKey.revokeTitle'), {
      type: 'warning',
      confirmButtonText: t('apiKey.revoke'),
    })
  } catch {
    return
  }
  const table = current()
  try {
    await (activeTab.value === 'all' ? revokeTenantApiKey(row.id) : revokeMyApiKey(row.id))
    ElMessage.success(t('apiKey.revokedDone'))
  } catch (e) {
    ElMessage.error(apiKeyErrorMessage(e))
  }
  await table.load()
}

/* ---------- 调用记录 ---------- */

const callsVisible = ref(false)
const callsKey = ref<ApiKey | null>(null)
const callsSource = ref<'mine' | 'tenant'>('mine')

function openCalls(row: ApiKey): void {
  callsKey.value = row
  callsSource.value = activeTab.value === 'all' ? 'tenant' : 'mine'
  callsVisible.value = true
}

/* ---------- 创建 ---------- */

const createVisible = ref(false)

/** 创建成功：刷新我的密钥（对话框仍显示完整密钥，等用户关闭） */
function onCreated(): void {
  void mine.search()
}

/* ---------- 页头 ---------- */

const downloading = ref(false)
const guideVisible = ref(false)

/** curl 示例：当前站点地址 + 设备列表 */
const curlExample = computed(() => `curl -H "Authorization: Bearer cdk_…" ${window.location.origin}/api/v1/devices`)

/** 下载 OpenAPI 文档；失败时提示原因 */
async function download(): Promise<void> {
  downloading.value = true
  try {
    await downloadOpenApi()
  } catch (e) {
    ElMessage.error(apiKeyErrorMessage(e))
  } finally {
    downloading.value = false
  }
}

/** 密钥的显示形式：cdk_<keyId>_…（secret 从不返回） */
function maskedKey(row: ApiKey): string {
  return `cdk_${row.keyId}_…`
}

onMounted(() => void current().load())

defineExpose({ allFilters, searchAll })
</script>

<template>
  <div>
    <PageHeader :title="$t('apiKey.title')" :subtitle="$t('apiKey.subtitle')">
      <template #actions>
        <el-button data-test="open-access-guide" :icon="Guide" @click="router.push({ path: '/access', query: { tab: 'api' } })">{{ $t('apiKey.accessGuide') }}</el-button>
        <el-button data-test="show-guide" :icon="Reading" @click="guideVisible = !guideVisible">{{ $t('apiKey.examples') }}</el-button>
        <el-button data-test="download-openapi" :icon="Download" :loading="downloading" @click="download">{{ $t('apiKey.download') }}</el-button>
        <el-button data-test="open-api-docs" :icon="Document" @click="router.push({ path: '/access', query: { tab: 'docs' } })">{{ $t('apiKey.onlineDocs') }}</el-button>
        <el-button :icon="Refresh" @click="current().load()">{{ $t('common.refresh') }}</el-button>
        <el-button v-if="activeTab === 'mine'" data-test="create" type="primary" :icon="Plus" @click="createVisible = true">{{ $t('apiKey.create') }}</el-button>
      </template>
    </PageHeader>

    <div v-if="guideVisible" data-test="guide" class="cd-panel guide">
      <p>{{ $t('apiKey.guideIntro') }}</p>
      <pre class="mono curl">{{ curlExample }}</pre>
      <ul class="cd-muted">
        <li>{{ $t('apiKey.guideScope') }}</li>
        <li>{{ $t('apiKey.guideLimit') }}</li>
        <li>{{ $t('apiKey.guideErrors') }}</li>
      </ul>
    </div>

    <div class="cd-panel">
      <el-tabs v-model="activeTab">
        <el-tab-pane :label="$t('apiKey.mine')" name="mine">
          <el-skeleton v-if="!mineLoaded" :rows="5" animated />
          <template v-else>
            <el-table v-loading="mineLoading" :data="mineItems" row-key="id">
              <el-table-column :label="$t('common.name')" prop="name" min-width="140" />
              <el-table-column :label="$t('apiKey.key')" min-width="190">
                <template #default="{ row }"><span class="mono">{{ maskedKey(row) }}</span></template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.access')" width="130">
                <template #default="{ row }">
                  <el-tag :type="row.access === 'READ_ONLY' ? 'info' : 'warning'" size="small" disable-transitions>
                    {{ $t(row.access === 'READ_ONLY' ? 'apiKey.readOnly' : 'apiKey.full') }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.rateLimit')" width="100">
                <template #default="{ row }">{{ $t('apiKey.rate', { n: row.rateLimit }) }}</template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.lastUsed')" min-width="150">
                <template #default="{ row }">
                  <RelativeTime :value="row.lastUsedAt" />
                  <span v-if="row.lastUsedIp" class="cd-muted ip">{{ row.lastUsedIp }}</span>
                </template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.expiresAt')" width="180">
                <template #default="{ row }">
                  <span data-test="expires" :class="{ expired: row.expired }">
                    {{ row.expiresAt ? formatDateTime(row.expiresAt) : $t('apiKey.never') }}<template v-if="row.expired">{{ $t('apiKey.expired') }}</template>
                  </span>
                </template>
              </el-table-column>
              <el-table-column :label="$t('common.status')" width="100">
                <template #default="{ row }">
                  <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" disable-transitions>
                    {{ $t(row.status === 'ACTIVE' ? 'apiKey.active' : 'apiKey.revoked') }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column :label="$t('common.actions')" width="160" fixed="right">
                <template #default="{ row }">
                  <el-button data-test="calls" link type="primary" @click="openCalls(row)">{{ $t('apiKey.calls') }}</el-button>
                  <el-button v-if="row.status === 'ACTIVE'" data-test="revoke" link type="danger" @click="revoke(row)">{{ $t('apiKey.revoke') }}</el-button>
                </template>
              </el-table-column>
              <template #empty>
                <el-empty v-if="mineFailed" :description="$t('common.loadFailed')">
                  <el-button type="primary" @click="mine.load()">{{ $t('common.retry') }}</el-button>
                </el-empty>
                <el-empty v-else :description="$t('apiKey.empty')">
                  <el-button data-test="empty-create" type="primary" @click="createVisible = true">{{ $t('apiKey.create') }}</el-button>
                </el-empty>
              </template>
            </el-table>
            <el-pagination
              v-model:current-page="minePage"
              v-model:page-size="mineSize"
              class="cd-pager"
              layout="total, sizes, prev, pager, next"
              :page-sizes="PAGE_SIZES"
              :total="mineTotal"
              @current-change="mine.onPageChange"
              @size-change="mine.onSizeChange"
            />
          </template>
        </el-tab-pane>

        <el-tab-pane v-if="canManageAll" :label="$t('apiKey.all')" name="all">
          <FilterBar @search="searchAll" @reset="resetAll">
            <el-form-item :label="$t('common.name')">
              <el-input v-model="allFilters.keyword" clearable :placeholder="$t('apiKey.nameFilter')" class="filter-input" />
            </el-form-item>
            <el-form-item :label="$t('apiKey.username')">
              <el-input v-model="allFilters.username" data-test="filter-username" clearable :placeholder="$t('apiKey.usernamePlaceholder')" class="filter-input" />
            </el-form-item>
            <el-form-item :label="$t('common.status')">
              <el-select v-model="allFilters.status" data-test="filter-status" clearable :placeholder="$t('common.all')" class="filter-select">
                <el-option :label="$t('apiKey.active')" value="ACTIVE" />
                <el-option :label="$t('apiKey.revoked')" value="REVOKED" />
              </el-select>
            </el-form-item>
          </FilterBar>
          <el-skeleton v-if="!allLoaded" :rows="5" animated />
          <template v-else>
            <el-table v-loading="allLoading" :data="allItems" row-key="id">
              <el-table-column :label="$t('common.name')" prop="name" min-width="130" />
              <el-table-column :label="$t('apiKey.owner')" min-width="120">
                <template #default="{ row }">{{ row.user ? displayNameOf(row.user) : '—' }}</template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.key')" min-width="190">
                <template #default="{ row }"><span class="mono">{{ maskedKey(row) }}</span></template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.access')" width="130">
                <template #default="{ row }">
                  <el-tag :type="row.access === 'READ_ONLY' ? 'info' : 'warning'" size="small" disable-transitions>
                    {{ $t(row.access === 'READ_ONLY' ? 'apiKey.readOnly' : 'apiKey.full') }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.rateLimit')" width="100">
                <template #default="{ row }">{{ $t('apiKey.rate', { n: row.rateLimit }) }}</template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.lastUsed')" min-width="150">
                <template #default="{ row }">
                  <RelativeTime :value="row.lastUsedAt" />
                  <span v-if="row.lastUsedIp" class="cd-muted ip">{{ row.lastUsedIp }}</span>
                </template>
              </el-table-column>
              <el-table-column :label="$t('apiKey.expiresAt')" width="180">
                <template #default="{ row }">
                  <span data-test="expires" :class="{ expired: row.expired }">
                    {{ row.expiresAt ? formatDateTime(row.expiresAt) : $t('apiKey.never') }}<template v-if="row.expired">{{ $t('apiKey.expired') }}</template>
                  </span>
                </template>
              </el-table-column>
              <el-table-column :label="$t('common.status')" width="100">
                <template #default="{ row }">
                  <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" disable-transitions>
                    {{ $t(row.status === 'ACTIVE' ? 'apiKey.active' : 'apiKey.revoked') }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column :label="$t('common.actions')" width="160" fixed="right">
                <template #default="{ row }">
                  <el-button data-test="calls" link type="primary" @click="openCalls(row)">{{ $t('apiKey.calls') }}</el-button>
                  <el-button v-if="row.status === 'ACTIVE'" data-test="revoke" link type="danger" @click="revoke(row)">{{ $t('apiKey.revoke') }}</el-button>
                </template>
              </el-table-column>
              <template #empty>
                <el-empty v-if="allFailed" :description="$t('common.loadFailed')">
                  <el-button type="primary" @click="all.load()">{{ $t('common.retry') }}</el-button>
                </el-empty>
                <el-empty v-else :description="$t('apiKey.noMatch')" />
              </template>
            </el-table>
            <el-pagination
              v-model:current-page="allPage"
              v-model:page-size="allSize"
              class="cd-pager"
              layout="total, sizes, prev, pager, next"
              :page-sizes="PAGE_SIZES"
              :total="allTotal"
              @current-change="all.onPageChange"
              @size-change="all.onSizeChange"
            />
          </template>
        </el-tab-pane>
      </el-tabs>
    </div>

    <ApiKeyCreateDialog v-model="createVisible" :max-rate-limit="maxRateLimit" @created="onCreated" />
    <ApiCallsDrawer v-model="callsVisible" :api-key="callsKey" :source="callsSource" />
  </div>
</template>

<style scoped>
.guide {
  margin-bottom: var(--cd-space-3);
}
.guide p {
  margin: 0 0 var(--cd-space-2);
}
.guide ul {
  margin: var(--cd-space-2) 0 0;
  padding-left: 20px;
  line-height: 1.8;
}
.curl {
  margin: 0;
  padding: var(--cd-space-2) var(--cd-space-3);
  overflow-x: auto;
  border-radius: var(--cd-radius-sm);
  background: var(--el-fill-color-light);
  color: var(--el-text-color-primary);
}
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
.filter-input {
  width: 180px;
}
.filter-select {
  width: 120px;
}
</style>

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
 * 加载、吊销、下载的每条失败路径都提示按错误码映射的中文文案（apiKeyErrorMessage），从不显示后端原始 detail、从不静默。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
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
    await ElMessageBox.confirm(`吊销密钥「${row.name}」？吊销后使用该密钥的集成立即失效，不可恢复。`, '吊销密钥', {
      type: 'warning',
      confirmButtonText: '吊销',
      cancelButtonText: '取消',
    })
  } catch {
    return
  }
  const table = current()
  try {
    await (activeTab.value === 'all' ? revokeTenantApiKey(row.id) : revokeMyApiKey(row.id))
    ElMessage.success('已吊销')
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

/** 下载 OpenAPI 文档；失败提示中文文案 */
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
    <PageHeader title="API 密钥" subtitle="供第三方系统以你的身份调用开放接口；密钥的权限不超过你本人，可设为只读。">
      <template #actions>
        <el-button data-test="open-access-guide" :icon="Guide" @click="router.push({ path: '/access', query: { tab: 'api' } })">接入说明</el-button>
        <el-button data-test="show-guide" :icon="Reading" @click="guideVisible = !guideVisible">调用示例</el-button>
        <el-button data-test="download-openapi" :icon="Download" :loading="downloading" @click="download">下载 OpenAPI 文档</el-button>
        <el-button data-test="open-api-docs" :icon="Document" @click="router.push({ path: '/access', query: { tab: 'docs' } })">在线文档</el-button>
        <el-button :icon="Refresh" @click="current().load()">刷新</el-button>
        <el-button v-if="activeTab === 'mine'" data-test="create" type="primary" :icon="Plus" @click="createVisible = true">创建密钥</el-button>
      </template>
    </PageHeader>

    <div v-if="guideVisible" data-test="guide" class="cd-panel guide">
      <p>在请求头带上密钥即可调用开放接口，例如查询设备列表：</p>
      <pre class="mono curl">{{ curlExample }}</pre>
      <ul class="cd-muted">
        <li>密钥只能调用开放接口（产品、设备、遥测、告警、批量任务、组织、仪表盘、报表等），完整清单见 OpenAPI 文档。</li>
        <li>每把密钥按设定的「次/秒」限流，超过返回 429；响应头 X-RateLimit-Limit / X-RateLimit-Remaining 给出额度。</li>
        <li>错误响应为 problem+json，按其中的 code 字段区分错误；详细说明见仓库文档 docs/open-api.md。</li>
      </ul>
    </div>

    <div class="cd-panel">
      <el-tabs v-model="activeTab">
        <el-tab-pane label="我的密钥" name="mine">
          <el-skeleton v-if="!mineLoaded" :rows="5" animated />
          <template v-else>
            <el-table v-loading="mineLoading" :data="mineItems" row-key="id">
              <el-table-column label="名称" prop="name" min-width="140" />
              <el-table-column label="密钥" min-width="190">
                <template #default="{ row }"><span class="mono">{{ maskedKey(row) }}</span></template>
              </el-table-column>
              <el-table-column label="访问级别" width="110">
                <template #default="{ row }">
                  <el-tag :type="row.access === 'READ_ONLY' ? 'info' : 'warning'" size="small" disable-transitions>
                    {{ row.access === 'READ_ONLY' ? '只读' : '同用户权限' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="限流" width="90">
                <template #default="{ row }">{{ row.rateLimit }} 次/秒</template>
              </el-table-column>
              <el-table-column label="最后使用" min-width="150">
                <template #default="{ row }">
                  <RelativeTime :value="row.lastUsedAt" />
                  <span v-if="row.lastUsedIp" class="cd-muted ip">{{ row.lastUsedIp }}</span>
                </template>
              </el-table-column>
              <el-table-column label="过期时间" width="160">
                <template #default="{ row }">
                  <span data-test="expires" :class="{ expired: row.expired }">
                    {{ row.expiresAt ? formatDateTime(row.expiresAt) : '不过期' }}<template v-if="row.expired">（已过期）</template>
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" disable-transitions>
                    {{ row.status === 'ACTIVE' ? '有效' : '已吊销' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="150">
                <template #default="{ row }">
                  <el-button data-test="calls" link type="primary" @click="openCalls(row)">调用记录</el-button>
                  <el-button v-if="row.status === 'ACTIVE'" data-test="revoke" link type="danger" @click="revoke(row)">吊销</el-button>
                </template>
              </el-table-column>
              <template #empty>
                <el-empty v-if="mineFailed" description="加载失败，点击重试">
                  <el-button type="primary" @click="mine.load()">重试</el-button>
                </el-empty>
                <el-empty v-else description="还没有 API 密钥">
                  <el-button data-test="empty-create" type="primary" @click="createVisible = true">创建密钥</el-button>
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

        <el-tab-pane v-if="canManageAll" label="全部密钥" name="all">
          <FilterBar @search="searchAll" @reset="resetAll">
            <el-form-item label="名称">
              <el-input v-model="allFilters.keyword" clearable placeholder="名称或 keyId" class="filter-input" />
            </el-form-item>
            <el-form-item label="用户名">
              <el-input v-model="allFilters.username" data-test="filter-username" clearable placeholder="所属用户的用户名" class="filter-input" />
            </el-form-item>
            <el-form-item label="状态">
              <el-select v-model="allFilters.status" data-test="filter-status" clearable placeholder="全部" class="filter-select">
                <el-option label="有效" value="ACTIVE" />
                <el-option label="已吊销" value="REVOKED" />
              </el-select>
            </el-form-item>
          </FilterBar>
          <el-skeleton v-if="!allLoaded" :rows="5" animated />
          <template v-else>
            <el-table v-loading="allLoading" :data="allItems" row-key="id">
              <el-table-column label="名称" prop="name" min-width="130" />
              <el-table-column label="所属用户" min-width="120">
                <template #default="{ row }">{{ row.user ? displayNameOf(row.user) : '—' }}</template>
              </el-table-column>
              <el-table-column label="密钥" min-width="190">
                <template #default="{ row }"><span class="mono">{{ maskedKey(row) }}</span></template>
              </el-table-column>
              <el-table-column label="访问级别" width="110">
                <template #default="{ row }">
                  <el-tag :type="row.access === 'READ_ONLY' ? 'info' : 'warning'" size="small" disable-transitions>
                    {{ row.access === 'READ_ONLY' ? '只读' : '同用户权限' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="限流" width="90">
                <template #default="{ row }">{{ row.rateLimit }} 次/秒</template>
              </el-table-column>
              <el-table-column label="最后使用" min-width="150">
                <template #default="{ row }">
                  <RelativeTime :value="row.lastUsedAt" />
                  <span v-if="row.lastUsedIp" class="cd-muted ip">{{ row.lastUsedIp }}</span>
                </template>
              </el-table-column>
              <el-table-column label="过期时间" width="160">
                <template #default="{ row }">
                  <span data-test="expires" :class="{ expired: row.expired }">
                    {{ row.expiresAt ? formatDateTime(row.expiresAt) : '不过期' }}<template v-if="row.expired">（已过期）</template>
                  </span>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'info'" size="small" disable-transitions>
                    {{ row.status === 'ACTIVE' ? '有效' : '已吊销' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="150">
                <template #default="{ row }">
                  <el-button data-test="calls" link type="primary" @click="openCalls(row)">调用记录</el-button>
                  <el-button v-if="row.status === 'ACTIVE'" data-test="revoke" link type="danger" @click="revoke(row)">吊销</el-button>
                </template>
              </el-table-column>
              <template #empty>
                <el-empty v-if="allFailed" description="加载失败，点击重试">
                  <el-button type="primary" @click="all.load()">重试</el-button>
                </el-empty>
                <el-empty v-else description="没有符合条件的密钥" />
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

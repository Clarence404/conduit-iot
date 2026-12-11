<script setup lang="ts">
/**
 * 告警中心（V0.5-B spec 7，菜单「告警 → 告警中心」）：默认显示「活跃与待确认」，可按状态、级别、规则类型、产品、设备与开启时间筛选；
 * 行内「确认」（可填备注）与勾选后「批量确认」（一次最多 100 条），行内「详情」进入详情页。useTable 服务端分页，默认每页 10 条。
 * 可见时每 10 秒刷新（页面隐藏即暂停）；有勾选或确认对话框打开时跳过自动刷新，避免勾选被刷掉。
 * 写操作只对有 alarm.ack 的身份显示（只读身份隐藏勾选列与按钮），行级 canAck 为 false 或已确认的行不可勾选。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { Refresh } from '@element-plus/icons-vue'
import { listAlarms, type AlarmQuery, type AlarmRuleType, type AlarmSeverity, type AlarmStateFilter, type AlarmView } from '@/api/alarms'
import { RULE_TYPE_LABELS, STATE_FILTER_OPTIONS } from '@/utils/alarm'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { usePermission } from '@/composables/usePermission'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'
import FilterBar from '@/components/FilterBar.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmStateTag from '@/components/alarm/AlarmStateTag.vue'
import AckDialog from '@/components/alarm/AckDialog.vue'

const REFRESH_MS = 10_000

const router = useRouter()
const { canAckAlarm, canManageRule } = usePermission()

/** 筛选栏正在编辑的条件；点「查询」才生效 */
const filters = reactive<{
  state: AlarmStateFilter
  severity: AlarmSeverity | ''
  type: AlarmRuleType | ''
  productKey: string
  deviceKey: string
  range: [Date, Date] | null
}>({ state: 'OPEN_OR_UNACKED', severity: '', type: '', productKey: '', deviceKey: '', range: null })
/** 已应用的条件：翻页、刷新沿用它 */
let applied: AlarmQuery = { state: 'OPEN_OR_UNACKED' }

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<AlarmView>((p, s) =>
  listAlarms({ ...applied, page: p, size: s }),
)

const selected = ref<AlarmView[]>([])
const ackVisible = ref(false)
const ackIds = ref<number[]>([])

/** 把筛选栏条件应用到列表并回到第 1 页 */
function search(): Promise<void> {
  applied = { state: filters.state }
  if (filters.severity) applied.severity = filters.severity
  if (filters.type) applied.type = filters.type
  if (filters.productKey.trim()) applied.productKey = filters.productKey.trim()
  if (filters.deviceKey.trim()) applied.deviceKey = filters.deviceKey.trim()
  if (filters.range) {
    applied.from = filters.range[0].getTime()
    applied.to = filters.range[1].getTime()
  }
  page.value = 1
  return load()
}

/** 清空筛选（状态回到默认「活跃与待确认」）并重新查询 */
function reset(): Promise<void> {
  Object.assign(filters, { state: 'OPEN_OR_UNACKED', severity: '', type: '', productKey: '', deviceKey: '', range: null })
  return search()
}

/** 行是否可勾选 / 确认：本行 canAck 且尚未确认 */
function ackable(row: AlarmView): boolean {
  return row.canAck && row.ackedAt === null
}

/** 打开确认对话框（行内为单条，批量为勾选项；一次最多 100 条） */
function openAck(rows: AlarmView[]) {
  ackIds.value = rows.map((r) => r.id).slice(0, 100)
  ackVisible.value = true
}

/** 确认完成后清除勾选并刷新当前页 */
async function onAcked() {
  selected.value = []
  await load()
}

function openDetail(row: AlarmView) {
  void router.push({ name: 'alarm-detail', params: { id: row.id } })
}

const canConfigureRules = computed(() => router.hasRoute('alarm-rules') && canManageRule.value)

// 自动刷新：有勾选或确认对话框打开时跳过
const poller = createVisiblePoller(async () => {
  if (loaded.value && (selected.value.length > 0 || ackVisible.value)) return
  await load()
}, REFRESH_MS)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())

defineExpose({ filters, search })
</script>

<template>
  <div>
    <PageHeader title="告警中心" subtitle="规则触发的告警在这里查看与确认；已恢复且已确认的告警自动关闭。每 10 秒自动刷新。">
      <template #actions>
        <el-button
          v-if="canAckAlarm"
          data-test="batch-ack"
          type="primary"
          :disabled="selected.length === 0"
          @click="openAck(selected)"
        >
          批量确认<template v-if="selected.length">（{{ selected.length }}）</template>
        </el-button>
        <el-button :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <div class="cd-panel">
      <FilterBar @search="search" @reset="reset">
        <el-form-item label="状态">
          <el-select v-model="filters.state" class="filter-select">
            <el-option v-for="o in STATE_FILTER_OPTIONS" :key="o.value" :label="o.label" :value="o.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="级别">
          <el-select v-model="filters.severity" clearable placeholder="全部" class="filter-select short">
            <el-option label="紧急" value="CRITICAL" />
            <el-option label="重要" value="MAJOR" />
            <el-option label="次要" value="MINOR" />
          </el-select>
        </el-form-item>
        <el-form-item label="规则类型">
          <el-select v-model="filters.type" clearable placeholder="全部" class="filter-select short">
            <el-option v-for="(label, value) in RULE_TYPE_LABELS" :key="value" :label="label" :value="value" />
          </el-select>
        </el-form-item>
        <el-form-item label="产品">
          <el-input v-model="filters.productKey" clearable placeholder="产品 Key" class="filter-input" />
        </el-form-item>
        <el-form-item label="设备">
          <el-input v-model="filters.deviceKey" clearable placeholder="设备 Key" class="filter-input" />
        </el-form-item>
        <el-form-item label="开启时间">
          <el-date-picker v-model="filters.range" type="datetimerange" range-separator="至" start-placeholder="开始" end-placeholder="结束" class="filter-range" />
        </el-form-item>
      </FilterBar>

      <el-skeleton v-if="!loaded" :rows="5" animated />
      <template v-else>
        <el-table v-loading="loading" :data="items" row-key="id" @selection-change="selected = $event">
          <el-table-column v-if="canAckAlarm" type="selection" width="44" :selectable="ackable" />
          <el-table-column label="级别" width="80">
            <template #default="{ row }"><AlarmSeverityTag :severity="row.severity" /></template>
          </el-table-column>
          <el-table-column label="状态" width="90">
            <template #default="{ row }"><AlarmStateTag :state="row.state" /></template>
          </el-table-column>
          <el-table-column label="规则" min-width="150">
            <template #default="{ row }">
              <router-link :to="{ name: 'alarm-detail', params: { id: row.id } }">{{ row.ruleName }}</router-link>
              <div class="cd-muted">{{ RULE_TYPE_LABELS[row.ruleType as AlarmRuleType] ?? row.ruleType }}</div>
            </template>
          </el-table-column>
          <el-table-column label="设备" min-width="150">
            <template #default="{ row }">
              <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey }, query: { tab: 'alarms' } }">{{ row.deviceName ?? row.deviceKey }}</router-link>
              <div class="cd-muted">{{ row.productName ?? row.productKey }}<template v-if="row.siteName"> · {{ row.siteName }}</template></div>
            </template>
          </el-table-column>
          <el-table-column label="说明" min-width="220" show-overflow-tooltip>
            <template #default="{ row }">{{ row.openMessage ?? '—' }}</template>
          </el-table-column>
          <el-table-column label="开启时间" width="120">
            <template #default="{ row }"><RelativeTime :value="row.openedAt" /></template>
          </el-table-column>
          <el-table-column label="恢复时间" width="120">
            <template #default="{ row }"><RelativeTime :value="row.recoveredAt" /></template>
          </el-table-column>
          <el-table-column label="确认" width="120">
            <template #default="{ row }">
              <template v-if="row.ackedAt">{{ row.ackedByName ?? '已确认' }}</template>
              <span v-else class="cd-muted">未确认</span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="130" fixed="right">
            <template #default="{ row }">
              <el-button v-if="canAckAlarm && ackable(row)" data-test="row-ack" link type="primary" @click="openAck([row])">确认</el-button>
              <el-button data-test="detail" link type="primary" @click="openDetail(row)">详情</el-button>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="failed" description="加载失败，点击重试">
              <el-button type="primary" @click="load">重试</el-button>
            </el-empty>
            <el-empty v-else description="当前条件下没有告警">
              <el-button v-if="canConfigureRules" data-test="empty-rules" type="primary" @click="router.push({ name: 'alarm-rules' })">去配置规则</el-button>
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

    <AckDialog v-model="ackVisible" :ids="ackIds" @acked="onAcked" />
  </div>
</template>

<style scoped>
.filter-select {
  width: 140px;
}
.filter-select.short {
  width: 110px;
}
.filter-input {
  width: 150px;
}
.filter-range {
  width: 340px;
}
</style>

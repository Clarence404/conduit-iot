<script setup lang="ts">
/**
 * 设备详情「告警」标签（V0.5-B spec 7，?tab=alarms）：只查询该设备的告警（含已关闭，开启时刻倒序），
 * 显示级别、状态、规则、说明、开启与恢复时间，行内跳转告警详情；可见时每 10 秒刷新（页面隐藏即暂停），
 * 组件只在标签激活时挂载，离开即卸载、轮询随之停止。确认操作在告警中心与详情页进行，这里只读。
 */
import { onBeforeUnmount, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { listAlarms, type AlarmRuleType, type AlarmView } from '@/api/alarms'
import { manuallyClosed, RULE_TYPE_LABELS } from '@/utils/alarm'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { createVisiblePoller } from '@/composables/usePolling'
import RelativeTime from '@/components/RelativeTime.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmStateTag from '@/components/alarm/AlarmStateTag.vue'
import { useLocaleRef } from '@/i18n'

/** 英文文字更长：部分列宽与表单标签宽在英文界面下加宽（中文布局不变） */
const locale = useLocaleRef()

const props = defineProps<{ deviceKey: string }>()
const router = useRouter()

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<AlarmView>((p, s) =>
  listAlarms({ state: 'ALL', deviceKey: props.deviceKey, page: p, size: s }),
)

const poller = createVisiblePoller(() => load(), 10_000)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())
</script>

<template>
  <div>
    <el-skeleton v-if="!loaded" :rows="4" animated />
    <template v-else>
      <el-table v-loading="loading" :data="items" row-key="id">
        <el-table-column :label="$t('alarm.column.severity')" width="80">
          <template #default="{ row }"><AlarmSeverityTag :severity="row.severity" /></template>
        </el-table-column>
        <el-table-column :label="$t('common.status')" :width="locale === 'en' ? 130 : 100">
          <template #default="{ row }"><AlarmStateTag :state="row.state" /></template>
        </el-table-column>
        <el-table-column :label="$t('alarm.manualClose')" :width="locale === 'en' ? 140 : 90">
          <template #default="{ row }"><span data-test="manual-cell">{{ manuallyClosed(row) ? $t('common.yes') : '—' }}</span></template>
        </el-table-column>
        <el-table-column :label="$t('alarm.column.rule')" min-width="150">
          <template #default="{ row }">
            {{ row.ruleName }}
            <div class="cd-muted">{{ RULE_TYPE_LABELS[row.ruleType as AlarmRuleType] ?? row.ruleType }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="$t('alarm.column.message')" min-width="220" show-overflow-tooltip>
          <template #default="{ row }">{{ row.openMessage ?? '—' }}</template>
        </el-table-column>
        <el-table-column :label="$t('alarm.column.openedAt')" width="120">
          <template #default="{ row }"><RelativeTime :value="row.openedAt" /></template>
        </el-table-column>
        <el-table-column :label="$t('alarm.column.recoveredAt')" width="120">
          <template #default="{ row }"><RelativeTime :value="row.recoveredAt" /></template>
        </el-table-column>
        <el-table-column :label="$t('common.actions')" width="80">
          <template #default="{ row }">
            <el-button data-test="detail" link type="primary" @click="router.push({ name: 'alarm-detail', params: { id: row.id } })">{{ $t('common.detail') }}</el-button>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="$t('alarm.devicePanel.empty')" />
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
</template>

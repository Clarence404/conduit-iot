<script setup lang="ts">
/**
 * 设备表组件 DEVICE_TABLE（V0.6-A spec 5.3）：范围内某产品的设备，列为名称（链到设备详情）、在线、最后上报 + 所选属性的最新值；
 * 按名称排序，只显示前 limit 台，超出时显示「仅显示前 N 台，共 M 台」并链到资产工作台的对应节点（全租户时不带节点）。
 * 设备行与最新值由 useDashboardData 提供：未上报「—」（不补 0），最新值接口查不到的设备整行数值显示「无权查看或已删除」；范围不存在「范围不存在或无权查看」；失败「加载失败，重试」。
 */
import { computed } from 'vue'
import type { RouteLocationRaw } from 'vue-router'
import type { DeviceTableConfig } from '@/api/dashboards'
import type { LatestEntry, TableEntry } from '@/composables/useDashboardData'
import { orgRefKey } from '@/utils/orgScope'
import { DASH, noAccess, scopeNotFound, findValue, unitOf, valueText } from '@/utils/dashboardValue'
import WidgetCard from '../WidgetCard.vue'
import OnlineDot from '@/components/OnlineDot.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import { useI18n } from 'vue-i18n'

const props = defineProps<{ title?: string; config: DeviceTableConfig; table?: TableEntry; latest: Map<string, LatestEntry> }>()
const emit = defineEmits<{ retry: [] }>()
const { t } = useI18n()

const rows = computed(() => (props.table?.status === 'ok' ? props.table.rows : []))
const total = computed(() => (props.table?.status === 'ok' ? props.table.total : 0))
/** 有所选属性时，任一行的最新值请求失败即整个组件失败 */
const latestFailed = computed(() => props.config.properties.length > 0 && rows.value.some((r) => props.latest.get(r.deviceKey) === 'error'))

/** 属性列表头：「名称（单位）」，取第一台有该属性的设备的物模型信息，没有时为标识 */
function header(identifier: string): string {
  for (const r of rows.value) {
    const v = findValue(props.latest.get(r.deviceKey), identifier)
    if (v) return v.unit ? t('common.named', { name: v.name, identifier: v.unit }) : v.name
  }
  return identifier
}

/** 单元格：值 + 单位；未上报「—」；最新值接口查不到该设备（无权或刚删除）「无权查看或已删除」 */
function cell(deviceKey: string, identifier: string): string {
  const entry = props.latest.get(deviceKey)
  if (entry === 'missing') return noAccess()
  const v = findValue(entry, identifier)
  const text = valueText(v)
  const unit = unitOf(v, {})
  return text === DASH || v?.enumLabel || !unit ? text : `${text} ${unit}`
}

/** 资产工作台的对应节点 */
const workbench = computed<RouteLocationRaw>(() =>
  props.config.scope.type === 'TENANT' ? { name: 'assets' } : { name: 'assets', query: { node: orgRefKey(props.config.scope) } },
)
</script>

<template>
  <WidgetCard
    :title="title"
    :loading="table === undefined"
    :error="table?.status === 'error' || latestFailed"
    :message="table?.status === 'scopeNotFound' ? scopeNotFound() : null"
    @retry="emit('retry')"
  >
    <div class="table">
      <el-table :data="rows" size="small" height="100%" row-key="deviceKey">
        <el-table-column :label="$t('common.name')" min-width="120" show-overflow-tooltip>
          <template #default="{ row }">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: row.deviceKey } }">{{ row.name }}</router-link>
          </template>
        </el-table-column>
        <el-table-column :label="$t('presence.online')" width="64">
          <template #default="{ row }"><OnlineDot :online="row.online" /></template>
        </el-table-column>
        <el-table-column :label="$t('device.list.lastReport')" width="100">
          <template #default="{ row }"><RelativeTime :value="row.lastReportAt" /></template>
        </el-table-column>
        <el-table-column v-for="id in config.properties" :key="id" :label="header(id)" min-width="100">
          <template #default="{ row }"><span data-test="value-cell">{{ cell(row.deviceKey, id) }}</span></template>
        </el-table-column>
        <template #empty><span class="muted">{{ $t('dashboard.widget.noDevicesInScope') }}</span></template>
      </el-table>
    </div>
    <div v-if="total > rows.length" class="note" data-test="truncation">
      <router-link :to="workbench">{{ $t('dashboard.widget.truncated', { shown: rows.length, total }) }}</router-link>
    </div>
  </WidgetCard>
</template>

<style scoped>
.table {
  flex: 1;
  min-height: 0;
}
.note {
  font-size: 12px;
  padding-top: var(--cd-space-1);
}
.muted {
  color: var(--cd-text-muted);
}
</style>

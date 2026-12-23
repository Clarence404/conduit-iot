<script setup lang="ts">
/**
 * 告警规则表格与操作（V0.5-B spec 9）：规则管理页与产品详情「规则」标签共用。
 * productKey 与 type 是过滤条件（规则管理页的筛选栏传入，可为空 = 全部）；locked 为真时表示嵌在产品详情里：隐藏产品列，新建对话框锁定该产品。
 * 列：名称（属性已不存在时标「属性已不存在」，规则保留但不再触发）、类型、级别、产品与范围、参数摘要、活跃告警数（链接到告警中心）、
 * 启用开关、操作（编辑、删除）。useTable 服务端分页，默认每页 10 条。写操作按 rule.manage 显示：enforce 下以行上的 permissions 为准，
 * shadow 下按 canManageRule；只读身份隐藏而不是禁用。启用 / 停用与删除后刷新当前页，失败提示接口错误并刷新以回到服务端状态。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { deleteAlarmRule, disableAlarmRule, enableAlarmRule, listAlarmRules, type RuleView } from '@/api/alarmRules'
import type { AlarmRuleType } from '@/api/alarms'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { RULE_TYPE_LABELS } from '@/utils/alarm'
import { ruleSummary } from '@/utils/alarmRules'
import { PAGE_SIZES } from '@/utils/pagination'
import { useTable } from '@/composables/useTable'
import { usePermission } from '@/composables/usePermission'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmRuleDialog from '@/components/alarm/AlarmRuleDialog.vue'

const props = defineProps<{ productKey?: string; type?: AlarmRuleType | ''; locked?: boolean }>()

const { canManageRule } = usePermission()

const { items, total, page, size, loading, loaded, failed, load, onSizeChange, onPageChange } = useTable<RuleView>((p, s) =>
  listAlarmRules({ productKey: props.productKey, type: props.type || undefined, page: p, size: s }),
)

const dialogVisible = ref(false)
const editing = ref<RuleView | null>(null)
const busy = ref(new Set<number>())

// 过滤条件变化后回到第 1 页重新查询
watch(
  () => [props.productKey, props.type],
  () => {
    page.value = 1
    void load()
  },
)

/** 该行是否可写：enforce 下看行上的 permissions，shadow 下看全局身份 */
function writable(row: RuleView): boolean {
  return row.permissions ? row.permissions.includes('rule.manage') : canManageRule.value
}

/** 范围的显示：站点 > 项目 > 产品全部设备（只有编码，没有名称） */
function scopeText(row: RuleView): string {
  if (row.scopeSiteCode) return t('alarmRule.panel.scopeSite', { code: row.scopeSiteCode })
  if (row.scopeProjectCode) return t('alarmRule.panel.scopeProject', { code: row.scopeProjectCode })
  return t('alarmRule.panel.allDevices')
}

function openCreate() {
  editing.value = null
  dialogVisible.value = true
}

function openEdit(row: RuleView) {
  editing.value = row
  dialogVisible.value = true
}

/** 启用 / 停用；失败提示并刷新，使开关回到服务端状态 */
async function toggle(row: RuleView, on: boolean) {
  busy.value.add(row.id)
  try {
    await (on ? enableAlarmRule(row.id) : disableAlarmRule(row.id))
    ElMessage.success(t(on ? 'alarmRule.panel.turnedOn' : 'alarmRule.panel.turnedOff'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value.delete(row.id)
    await load()
  }
}

/** 删除规则（先确认；已有告警保留） */
async function remove(row: RuleView) {
  try {
    await confirmAction(t('alarmRule.panel.deleteConfirm', { name: row.name }), t('alarmRule.panel.deleteTitle'), { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteAlarmRule(row.id)
    ElMessage.success(t('common.deleted'))
    await load()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

const canCreate = computed(() => canManageRule.value)

defineExpose({ load })
void load()
</script>

<template>
  <div>
    <div class="toolbar">
      <span class="cd-muted">{{ $t('alarmRule.panel.hint') }}</span>
      <el-button v-if="canCreate" data-test="create-rule" type="primary" :icon="Plus" @click="openCreate">{{ $t('alarmRule.panel.create') }}</el-button>
    </div>
    <el-skeleton v-if="!loaded" :rows="4" animated />
    <template v-else>
      <el-table v-loading="loading" :data="items" row-key="id">
        <el-table-column :label="$t('alarm.column.rule')" min-width="180">
          <template #default="{ row }">
            {{ row.name }}
            <el-tag v-if="row.propertyMissing" type="warning" size="small" disable-transitions class="flag">{{ $t('alarmRule.panel.propertyMissing') }}</el-tag>
            <div class="cd-muted">{{ RULE_TYPE_LABELS[row.type as AlarmRuleType] ?? row.type }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="$t('alarmRule.panel.severity')" width="80">
          <template #default="{ row }"><AlarmSeverityTag :severity="row.severity" /></template>
        </el-table-column>
        <el-table-column v-if="!locked" :label="$t('alarmRule.panel.product')" min-width="140">
          <template #default="{ row }">{{ row.productName ?? row.productKey }}</template>
        </el-table-column>
        <el-table-column :label="$t('alarmRule.panel.scope')" width="140" show-overflow-tooltip>
          <template #default="{ row }">{{ scopeText(row) }}</template>
        </el-table-column>
        <el-table-column :label="$t('alarmRule.panel.condition')" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ ruleSummary(row) }}</template>
        </el-table-column>
        <el-table-column :label="$t('alarmRule.panel.activeAlarms')" width="100">
          <template #default="{ row }">
            <router-link v-if="row.activeAlarmCount > 0" :to="{ name: 'alarms' }">{{ row.activeAlarmCount }}</router-link>
            <span v-else class="cd-muted">0</span>
          </template>
        </el-table-column>
        <el-table-column :label="$t('alarmRule.panel.enabledColumn')" width="90">
          <template #default="{ row }">
            <el-switch v-if="writable(row)" :model-value="row.enabled" :loading="busy.has(row.id)" @change="toggle(row, $event as boolean)" />
            <el-tag v-else :type="row.enabled ? 'success' : 'info'" size="small" disable-transitions>{{ $t(row.enabled ? 'alarmRule.panel.enabled' : 'alarmRule.panel.disabled') }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column v-if="canCreate || items.some(writable)" :label="$t('common.actions')" width="120">
          <template #default="{ row }">
            <template v-if="writable(row)">
              <el-button data-test="edit-rule" link type="primary" @click="openEdit(row)">{{ $t('common.edit') }}</el-button>
              <el-button data-test="delete-rule" link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
            </template>
          </template>
        </el-table-column>
        <template #empty>
          <el-empty v-if="failed" :description="$t('common.loadFailed')">
            <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
          </el-empty>
          <el-empty v-else :description="$t(canCreate ? 'alarmRule.panel.emptyCreate' : 'alarmRule.panel.empty')">
            <el-button v-if="canCreate" data-test="empty-create" type="primary" @click="openCreate">{{ $t('alarmRule.panel.create') }}</el-button>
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
    <AlarmRuleDialog v-model="dialogVisible" :rule="editing" :product-key="locked ? productKey : undefined" @saved="load" />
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
.flag {
  margin-left: var(--cd-space-1);
}
</style>

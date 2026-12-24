<script setup lang="ts">
/**
 * 批量调整设备归属对话框（V0.6-A spec 3.4）：把勾选的设备移到目标站点，可选站点内的资产（不选 = 挂在站点、不挂资产）。
 * 目标用共享树形选择 OrgTreeSelect：先选站点（只可选站点），再选该站点下的资产（限定站点）；换站点时清空资产。
 * 全有或全无：400 ASSIGNMENT_INVALID 时以表格列出每台不能调整的设备与原因（没有任何设备被调整）；其他错误（站点 / 资产不存在、
 * 资产不属于站点、并发冲突等）提示服务端文案。成功后提示调整台数与未变化台数，清除组织树缓存（计数已变），发出 assigned 并关闭，
 * 由工作台刷新树、概览卡与表格。产品归属与网关绑定不变。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { useI18n } from 'vue-i18n'
import { deviceApi } from '@/api/devices'
import { assignmentErrors, problemMessage } from '@/api/errors'
import type { AssignBatchResult, DeviceView, OrgRef } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { useLocaleRef } from '@/i18n'

/** 当前界面语言：英文文案较长，列宽与标签宽度按它取值 */
const locale = useLocaleRef()

const props = defineProps<{ modelValue: boolean; devices: DeviceView[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; assigned: [result: AssignBatchResult] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

/** 逐台错误的一行；code 在渲染时按当前语言转为原因 */
interface ErrorRow {
  deviceKey: string
  name: string
  code: string
}

const { t } = useI18n()

/** 有词条的逐台错误码（不区分「不存在」与「无权」，同服务端） */
const REASON_CODES = ['DEVICE_NOT_FOUND', 'DEVICE_RETIRED']

/** 逐台错误码的原因文字；未知错误码原样显示 */
function reasonText(code: string): string {
  return REASON_CODES.includes(code) ? t(`assets.assign.reasons.${code}`) : code
}

const site = ref<OrgRef | null>(null)
const asset = ref<OrgRef | null>(null)
const errors = ref<ErrorRow[]>([])
const saving = ref(false)

const siteCode = computed(() => (site.value?.type === 'SITE' ? site.value.code ?? '' : ''))

// 每次打开都从空白开始
watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      site.value = null
      asset.value = null
      errors.value = []
    }
  },
)

// 换站点：原来选的资产不属于新站点，清空
watch(siteCode, () => {
  asset.value = null
  errors.value = []
})

/** 提交：未选站点时提示；成功后清除树缓存、发出 assigned 并关闭；逐台错误列表格，其他错误提示 */
async function submit(): Promise<void> {
  if (saving.value) return
  if (!siteCode.value) {
    ElMessage.warning(t('assets.assign.siteRequired'))
    return
  }
  saving.value = true
  errors.value = []
  try {
    const result = await deviceApi.assignBatch({
      deviceKeys: props.devices.map((d) => d.deviceKey),
      siteCode: siteCode.value,
      assetCode: asset.value?.type === 'ASSET' && asset.value.code ? asset.value.code : null,
    })
    ElMessage.success(t('assets.assign.done', { changed: result.changed, unchanged: result.unchanged }))
    invalidateOrgTree()
    emit('assigned', result)
    visible.value = false
  } catch (e) {
    const rows = assignmentErrors(e)
    if (rows.length) {
      const names = new Map(props.devices.map((d) => [d.deviceKey, d.name]))
      errors.value = rows.map((r) => ({ deviceKey: r.deviceKey, name: names.get(r.deviceKey) ?? r.deviceKey, code: r.code }))
    } else {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" :title="$t('assets.assign.title')" width="min(560px, 92vw)" :close-on-click-modal="false">
    <p class="assign__intro">{{ $t('assets.assign.intro', { n: devices.length }) }}</p>
    <el-form :label-width="locale === 'en' ? '120px' : '96px'" @submit.prevent="submit">
      <el-form-item :label="$t('assets.assign.targetSite')" required>
        <OrgTreeSelect v-model="site" :levels="['SITE']" :placeholder="$t('assets.assign.selectSite')" />
      </el-form-item>
      <el-form-item v-if="siteCode" :label="$t('assets.assign.asset')">
        <OrgTreeSelect v-model="asset" :levels="['ASSET']" :site="siteCode" :placeholder="$t('assets.assign.assetPlaceholder')" />
      </el-form-item>
    </el-form>
    <div v-if="errors.length" data-test="assign-errors" class="assign__errors">
      <el-alert type="error" :closable="false" show-icon :title="$t('assets.assign.failed')" />
      <el-table :data="errors" size="small" max-height="240">
        <el-table-column :label="$t('assets.assign.device')" min-width="200">
          <template #default="{ row }">
            {{ row.name }}
            <div class="cd-muted">{{ row.deviceKey }}</div>
          </template>
        </el-table-column>
        <el-table-column :label="$t('assets.assign.reason')" min-width="160">
          <template #default="{ row }">{{ reasonText(row.code) }}</template>
        </el-table-column>
      </el-table>
    </div>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="submit">{{ $t('assets.assign.submit') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.assign__intro {
  margin: 0 0 var(--cd-space-3);
  color: var(--el-text-color-secondary);
}

.assign__errors {
  display: flex;
  flex-direction: column;
  gap: var(--cd-space-2);
}
</style>

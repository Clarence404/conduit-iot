<script setup lang="ts">
/**
 * 批量调整设备归属对话框（V0.6-A spec 3.4）：把勾选的设备移到目标站点，可选站点内的资产（不选 = 挂在站点、不挂资产）。
 * 目标用共享树形选择 OrgTreeSelect：先选站点（只可选站点），再选该站点下的资产（限定站点）；换站点时清空资产。
 * 全有或全无：400 ASSIGNMENT_INVALID 时以表格列出每台不能调整的设备与中文原因（没有任何设备被调整）；其他错误（站点 / 资产不存在、
 * 资产不属于站点、并发冲突等）提示服务端文案。成功后提示调整台数与未变化台数，清除组织树缓存（计数已变），发出 assigned 并关闭，
 * 由工作台刷新树、概览卡与表格。产品归属与网关绑定不变。
 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { deviceApi } from '@/api/devices'
import { assignmentErrors, problemMessage } from '@/api/errors'
import type { AssignBatchResult, DeviceView, OrgRef } from '@/api/types'
import { invalidateOrgTree } from '@/utils/orgScope'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'

const props = defineProps<{ modelValue: boolean; devices: DeviceView[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; assigned: [result: AssignBatchResult] }>()

const visible = computed({
  get: () => props.modelValue,
  set: (v) => emit('update:modelValue', v),
})

/** 逐台错误的一行 */
interface ErrorRow {
  deviceKey: string
  name: string
  reason: string
}

/** 逐台错误码的中文原因（不区分「不存在」与「无权」，同服务端） */
const REASONS: Record<string, string> = {
  DEVICE_NOT_FOUND: '设备不存在或无权调整',
  DEVICE_RETIRED: '设备已退役',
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
    ElMessage.warning('请选择目标站点')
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
    ElMessage.success(`已调整 ${result.changed} 台，${result.unchanged} 台未变化`)
    invalidateOrgTree()
    emit('assigned', result)
    visible.value = false
  } catch (e) {
    const rows = assignmentErrors(e)
    if (rows.length) {
      const names = new Map(props.devices.map((d) => [d.deviceKey, d.name]))
      errors.value = rows.map((r) => ({ deviceKey: r.deviceKey, name: names.get(r.deviceKey) ?? r.deviceKey, reason: REASONS[r.code] ?? r.code }))
    } else {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog v-model="visible" title="调整归属" width="min(560px, 92vw)" :close-on-click-modal="false">
    <p class="assign__intro">已选 {{ devices.length }} 台设备，全部移到下面的位置。产品与网关绑定不变；任一台不能调整时整批不调整。</p>
    <el-form label-width="96px" @submit.prevent="submit">
      <el-form-item label="目标站点" required>
        <OrgTreeSelect v-model="site" :levels="['SITE']" placeholder="选择站点" />
      </el-form-item>
      <el-form-item v-if="siteCode" label="资产（可选）">
        <OrgTreeSelect v-model="asset" :levels="['ASSET']" :site="siteCode" placeholder="不选则直接挂在站点下" />
      </el-form-item>
    </el-form>
    <div v-if="errors.length" data-test="assign-errors" class="assign__errors">
      <el-alert type="error" :closable="false" show-icon title="以下设备不能调整，没有任何设备被调整" />
      <el-table :data="errors" size="small" max-height="240">
        <el-table-column label="设备" min-width="200">
          <template #default="{ row }">
            {{ row.name }}
            <div class="cd-muted">{{ row.deviceKey }}</div>
          </template>
        </el-table-column>
        <el-table-column label="原因" prop="reason" min-width="160" />
      </el-table>
    </div>
    <template #footer>
      <el-button @click="visible = false">取消</el-button>
      <el-button type="primary" :loading="saving" @click="submit">确定调整</el-button>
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

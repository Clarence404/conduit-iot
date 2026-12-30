<script setup lang="ts">
/** OPC UA 试读（V1.1-C）：让现场的采集程序马上读一次，并排显示服务器上的值、质量与换算后的值。不保存、不上报。 */
import { ref, watch } from 'vue'
import { opcuaApi, type CollectedDevice, type OpcUaAddressSpec, type OpcUaReadPoint } from '@/api/collector'
import { thingModelApi } from '@/api/thingModel'
import type { PropertyView } from '@/api/types'
import { useCollectorRequest } from '@/composables/useCollectorRequest'
import { t } from '@/i18n'
import { formatDateTime } from '@/utils/format'
import { opcuaHint } from '@/utils/opcua'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; device: CollectedDevice | null; address?: OpcUaAddressSpec }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const points = ref<OpcUaReadPoint[]>([])
const failure = ref('')
const model = ref(new Map<string, PropertyView>())
const { busy, problem, ask, cancel } = useCollectorRequest()

async function read() {
  const device = props.device
  if (!device) return
  points.value = []
  failure.value = ''
  const result = await ask(props.gatewayKey, async () => {
    model.value = new Map((await thingModelApi.list(device.productKey)).map((p) => [p.identifier, p]))
    return opcuaApi.startRead(props.gatewayKey, device.deviceKey, props.address)
  })
  if (result?.error) failure.value = opcuaHint(result.error)
  else if (result) points.value = result.points
}

/** 换算后的值：开关显示是 / 否，枚举带名称，其余带单位 */
function valueText(p: OpcUaReadPoint): string {
  if (p.value === undefined || p.value === null) return t('collector.testRead.invalid')
  if (typeof p.value === 'boolean') return p.value ? t('common.yes') : t('common.no')
  const property = model.value.get(p.property)
  const item = property?.enumItems?.find((e) => e.value === p.value)
  return item ? `${p.value} (${item.label})` : `${p.value}${property?.unit ? ` ${property.unit}` : ''}`
}

watch(
  () => props.modelValue,
  (open) => {
    cancel()
    if (open) void read()
  },
  { immediate: true },
)
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('collector.testRead.title', { name: device?.name ?? '' })"
    width="min(860px, 94vw)"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div class="head">
      <el-button :loading="busy" @click="read">{{ $t('collector.testRead.again') }}</el-button>
    </div>
    <el-alert v-if="problem || failure" type="error" :title="problem || failure" :closable="false" show-icon data-test="opcua-read-problem" />
    <el-table v-else v-loading="busy" :data="points" size="small" :empty-text="busy ? $t('collector.testRead.reading') : $t('common.noData')">
      <el-table-column :label="$t('collector.points.property')" min-width="180">
        <template #default="{ row }">
          {{ model.get(row.property)?.name ?? row.property }}
          <div class="cd-muted node">{{ row.node }}</div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('collector.testRead.raw')" min-width="120">
        <template #default="{ row }">{{ row.raw ?? '—' }}<div v-if="row.type" class="cd-muted">{{ row.type }}</div></template>
      </el-table-column>
      <el-table-column :label="$t('collector.opcua.read.quality')" min-width="120">
        <template #default="{ row }">{{ row.quality ?? $t('collector.opcua.read.good') }}</template>
      </el-table-column>
      <el-table-column :label="$t('collector.opcua.read.sourceTime')" min-width="150">
        <template #default="{ row }">{{ formatDateTime(row.sourceTime) }}</template>
      </el-table-column>
      <el-table-column :label="$t('collector.testRead.value')" min-width="190">
        <template #default="{ row }">
          <span v-if="row.error" class="error">{{ opcuaHint(row.error) }}</span>
          <strong v-else>{{ valueText(row) }}</strong>
        </template>
      </el-table-column>
    </el-table>
  </el-dialog>
</template>

<style scoped>
.head {
  display: flex;
  justify-content: flex-end;
  margin-bottom: var(--cd-space-3);
}
.node {
  overflow-wrap: anywhere;
}
.error {
  color: var(--el-color-danger);
}
</style>

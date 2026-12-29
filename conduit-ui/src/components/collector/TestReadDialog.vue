<script setup lang="ts">
/**
 * 试读（V1.1-B）：让现场的采集程序马上读一次，并排显示原始字节、原始值与换算后的值，地址差 1、字节顺序反了当场能看出来。
 * 不保存、不上报。address 不给时用已保存的地址。采集程序最多要等到设备超时，25 秒没有回复就提示。
 */
import { onBeforeUnmount, ref, watch } from 'vue'
import { collectorApi, type AddressSpec, type CollectedDevice, type TestReadPoint } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { thingModelApi } from '@/api/thingModel'
import type { PropertyView } from '@/api/types'
import { t } from '@/i18n'
import { errorHint } from '@/utils/modbus'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; device: CollectedDevice | null; address?: AddressSpec }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const TIMEOUT_MS = 25_000
const reading = ref(false)
const problem = ref('')
const points = ref<TestReadPoint[]>([])
const model = ref(new Map<string, PropertyView>())
let run = 0

/** 读一次；关闭或再次点击后，上一次的结果不再显示 */
async function read() {
  const device = props.device
  if (!device) return
  const mine = ++run
  reading.value = true
  problem.value = ''
  points.value = []
  try {
    if (!model.value.size) {
      model.value = new Map((await thingModelApi.list(device.productKey)).map((p) => [p.identifier, p]))
    }
    const id = await collectorApi.startTestRead(props.gatewayKey, device.deviceKey, props.address)
    const end = Date.now() + TIMEOUT_MS
    while (mine === run) {
      const result = await collectorApi.testRead(props.gatewayKey, id)
      if (mine !== run) return
      if (result.done) {
        points.value = result.points
        break
      }
      if (Date.now() > end) {
        problem.value = t('collector.testRead.noReply')
        break
      }
      await new Promise((resolve) => setTimeout(resolve, 700))
    }
  } catch (e) {
    if (mine === run) problem.value = problemMessage(e)
  } finally {
    if (mine === run) reading.value = false
  }
}

/** 换算后的值：开关显示是 / 否，枚举带名称，其余带单位 */
function valueText(p: TestReadPoint): string {
  if (p.value === undefined || p.value === null) return t('collector.testRead.invalid')
  if (typeof p.value === 'boolean') return p.value ? t('common.yes') : t('common.no')
  const property = model.value.get(p.property)
  const item = property?.enumItems?.find((e) => e.value === p.value)
  return item ? `${p.value} (${item.label})` : `${p.value}${property?.unit ? ` ${property.unit}` : ''}`
}

const target = () => props.address ?? props.device?.address

watch(
  () => props.modelValue,
  (open) => {
    run++
    if (open) {
      model.value = new Map()
      void read()
    }
  },
  { immediate: true },
)
onBeforeUnmount(() => run++)
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('collector.testRead.title', { name: device?.name ?? '' })"
    width="min(720px, 94vw)"
    append-to-body
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <div class="head">
      <span class="cd-muted">{{ target()?.host }}:{{ target()?.port }} · {{ $t('collector.unit', { unit: target()?.unitId ?? '' }) }}</span>
      <el-button :loading="reading" @click="read">{{ $t('collector.testRead.again') }}</el-button>
    </div>
    <el-alert v-if="problem" type="error" :title="problem" :closable="false" show-icon data-test="test-read-problem" />
    <el-table v-else v-loading="reading" :data="points" size="small" :empty-text="reading ? $t('collector.testRead.reading') : $t('common.noData')">
      <el-table-column :label="$t('collector.points.property')" min-width="130">
        <template #default="{ row }">{{ model.get(row.property)?.name ?? row.property }}</template>
      </el-table-column>
      <el-table-column :label="$t('collector.testRead.hex')" min-width="150">
        <template #default="{ row }"><code>{{ row.hex ?? '—' }}</code></template>
      </el-table-column>
      <el-table-column :label="$t('collector.testRead.raw')" min-width="100">
        <template #default="{ row }">{{ row.raw ?? '—' }}</template>
      </el-table-column>
      <el-table-column :label="$t('collector.testRead.value')" min-width="200">
        <template #default="{ row }">
          <span v-if="row.error" class="error">{{ errorHint(row.error) }}</span>
          <strong v-else>{{ valueText(row) }}</strong>
        </template>
      </el-table-column>
    </el-table>
  </el-dialog>
</template>

<style scoped>
.head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--cd-space-3);
  margin-bottom: var(--cd-space-3);
}
.error {
  color: var(--el-color-danger);
}
</style>

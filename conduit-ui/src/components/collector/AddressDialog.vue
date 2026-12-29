<script setup lang="ts">
/** 设置一台子设备的采集地址（V1.1-B）：保存前可以先试读；已设置的可以改为不再采集。 */
import { reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { collectorApi, type AddressSpec, type CollectedDevice, type CollectorView } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { DEFAULT_ADDRESS, FRAMING_LABELS, FRAMINGS } from '@/utils/modbus'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; device: CollectedDevice | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; saved: [view: CollectorView]; test: [address: AddressSpec] }>()

const form = reactive<AddressSpec>({ ...DEFAULT_ADDRESS })
const saving = ref(false)

watch(
  () => props.modelValue,
  (open) => {
    if (open) Object.assign(form, DEFAULT_ADDRESS, props.device?.address ?? {})
  },
  { immediate: true },
)

/** 当前填写的内容；没填地址时提示并返回 null */
function filled(): AddressSpec | null {
  if (!form.host.trim()) {
    ElMessage.warning(t('collector.address.hostRequired'))
    return null
  }
  return { ...form, host: form.host.trim() }
}

function test() {
  const address = filled()
  if (address) emit('test', address)
}

/** 保存；remove 为 true 时改为不再采集 */
async function save(remove = false) {
  const address = remove ? null : filled()
  if (saving.value || !props.device || (!remove && !address)) return
  saving.value = true
  try {
    emit('saved', await collectorApi.saveAddresses(props.gatewayKey, [{ deviceKey: props.device.deviceKey, address }]))
    emit('update:modelValue', false)
    ElMessage.success(t('common.saved'))
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('collector.address.title', { name: device?.name ?? '' })"
    width="min(520px, 94vw)"
    :close-on-click-modal="false"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <el-form label-width="120px" @submit.prevent="save()">
      <el-form-item :label="$t('collector.address.host')" required>
        <el-input v-model="form.host" maxlength="253" placeholder="192.168.1.20" data-test="address-host" />
      </el-form-item>
      <el-form-item :label="$t('collector.address.port')">
        <el-input-number v-model="form.port" :min="1" :max="65535" :precision="0" :controls="false" />
      </el-form-item>
      <el-form-item :label="$t('collector.address.framing')">
        <el-select v-model="form.framing">
          <el-option v-for="f in FRAMINGS" :key="f" :value="f" :label="FRAMING_LABELS[f]" />
        </el-select>
        <div class="cd-muted hint">{{ $t('collector.address.framingHint') }}</div>
      </el-form-item>
      <el-form-item :label="$t('collector.address.unitId')">
        <el-input-number v-model="form.unitId" :min="0" :max="255" :precision="0" :controls="false" />
      </el-form-item>
      <el-form-item :label="$t('collector.address.interval')">
        <el-input-number v-model="form.intervalSeconds" :min="1" :max="86400" :precision="0" />
        <span class="cd-muted seconds">{{ $t('collector.address.seconds') }}</span>
      </el-form-item>
    </el-form>
    <template #footer>
      <el-button v-if="device?.address" type="danger" plain class="left" :disabled="saving" @click="save(true)">{{ $t('collector.address.remove') }}</el-button>
      <el-button @click="test">{{ $t('collector.testRead.action') }}</el-button>
      <el-button @click="emit('update:modelValue', false)">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" :loading="saving" @click="save()">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.hint {
  flex-basis: 100%;
  line-height: 1.4;
  margin-top: var(--cd-space-1);
}
.seconds {
  margin-left: var(--cd-space-2);
}
.left {
  float: left;
}
</style>

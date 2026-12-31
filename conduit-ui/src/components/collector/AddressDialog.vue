<script setup lang="ts">
/**
 * 设置一台子设备从哪里读（V1.1-B，V1.1-C 加 OPC UA）：保存前可以先试读；已设置的可以改为不再采集。
 * 采集方式由产品的点表决定；产品还没有点表时由用户选。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { collectorApi, opcuaApi, type AddressSpec, type CollectedDevice, type CollectorView, type OpcUaAddressSpec, type ServerView } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { DEFAULT_ADDRESS, FRAMING_LABELS, FRAMINGS } from '@/utils/modbus'
import OpcUaAddressForm from './OpcUaAddressForm.vue'

const props = defineProps<{ modelValue: boolean; gatewayKey: string; device: CollectedDevice | null; servers?: ServerView[] }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; saved: [view: CollectorView]; test: [address: AddressSpec]; testOpcua: [address: OpcUaAddressSpec] }>()

const form = reactive<AddressSpec>({ ...DEFAULT_ADDRESS })
const opcua = ref<{ serverId: number | null; nodeKey: string; intervalSeconds: number }>({ serverId: null, nodeKey: '', intervalSeconds: 60 })
const method = ref<'MODBUS' | 'OPCUA'>('MODBUS')
const saving = ref(false)
const configured = computed(() => Boolean(props.device?.address || props.device?.opcua))

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    const d = props.device
    Object.assign(form, DEFAULT_ADDRESS, d?.address ?? {})
    opcua.value = {
      // 只有一个连接时直接选上
      serverId: d?.opcua?.serverId ?? (props.servers?.length === 1 ? props.servers[0]!.id : null),
      nodeKey: d?.opcua?.nodeKey ?? '',
      intervalSeconds: d?.opcua?.intervalSeconds ?? 60,
    }
    method.value = d?.method ?? (d?.opcua ? 'OPCUA' : 'MODBUS')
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

/** 当前填写的 OPC UA 设置；没选连接时提示并返回 null */
function filledOpcua(): OpcUaAddressSpec | null {
  const { serverId, nodeKey, intervalSeconds } = opcua.value
  if (serverId === null) {
    ElMessage.warning(t('collector.opcua.device.serverRequired'))
    return null
  }
  return { serverId, nodeKey: nodeKey.trim() || null, intervalSeconds }
}

function test() {
  if (method.value === 'OPCUA') {
    const settings = filledOpcua()
    if (settings) emit('testOpcua', settings)
    return
  }
  const address = filled()
  if (address) emit('test', address)
}

/** 保存；remove 为 true 时改为不再采集 */
async function save(remove = false) {
  const device = props.device
  if (saving.value || !device) return
  // 去掉时按现在存的是哪一种来去
  const useOpcua = remove ? Boolean(device.opcua) : method.value === 'OPCUA'
  const address = remove || useOpcua ? null : filled()
  const settings = remove || !useOpcua ? null : filledOpcua()
  if (!remove && !address && !settings) return
  saving.value = true
  try {
    emit(
      'saved',
      useOpcua
        ? await opcuaApi.saveAddresses(props.gatewayKey, [{ deviceKey: device.deviceKey, address: settings }])
        : await collectorApi.saveAddresses(props.gatewayKey, [{ deviceKey: device.deviceKey, address }]),
    )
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
      <el-form-item v-if="!device?.method" :label="$t('collector.opcua.device.method')">
        <el-radio-group v-model="method">
          <el-radio value="MODBUS">Modbus</el-radio>
          <el-radio value="OPCUA">OPC UA</el-radio>
        </el-radio-group>
      </el-form-item>
      <OpcUaAddressForm v-if="method === 'OPCUA'" v-model="opcua" :servers="servers ?? []" />
      <template v-else>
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
      </template>
    </el-form>
    <template #footer>
      <el-button v-if="configured" type="danger" plain class="left" :disabled="saving" @click="save(true)">{{ $t('collector.address.remove') }}</el-button>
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

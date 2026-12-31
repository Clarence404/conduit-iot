<script setup lang="ts">
/**
 * 连接参数对话框（设备信息卡的「连接参数」）：只显示产品选的那种接入协议（V1.1-D）。MQTT 为地址、端口、clientId、username、上报 topic 与 payload 示例。
 * 密码是设备密钥，只在创建或重置时显示，这里不出现。地址与端口由服务端给出（部署方可能改过端口、打开加密或关掉明文口），
 * 打开对话框时读取；读取失败时地址用当前页面的主机名、端口按 1883 显示。
 */
import { computed, ref, watch } from 'vue'
import { t } from '@/i18n'
import { getConnection } from '@/api/devices'
import type { AccessProtocol, DeviceConnection } from '@/api/types'
import { protocolLabel } from '@/utils/protocol'
import { buildCoapInfo, buildConnectionInfo, buildHttpExample } from '@/utils/connection'

const props = defineProps<{ modelValue: boolean; productKey: string; deviceKey: string; protocol?: AccessProtocol }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const server = ref<DeviceConnection>({ host: null, port: 1883, tlsPort: null, coapPort: null, coapTlsPort: null })
const info = computed(() =>
  buildConnectionInfo(props.productKey, props.deviceKey, server.value.host ?? window.location.hostname),
)

/** HTTP 上报的地址：经网页入口转到接入服务，因此与当前页面同一地址 */
const httpUrl = `${window.location.origin}/api/v1/device-data`
const httpExample = computed(() => buildHttpExample(httpUrl, props.deviceKey, t('device.connection.secretPlaceholder')))

/** CoAP 与网页同一主机；有加密端口时示例用加密的 */
const coap = computed(() => {
  const { coapPort, coapTlsPort } = server.value
  if (!coapPort) return null
  const base = coapTlsPort ? `coaps://${window.location.hostname}:${coapTlsPort}` : `coap://${window.location.hostname}:${coapPort}`
  return buildCoapInfo(base, props.deviceKey, t('device.connection.secretPlaceholder'))
})

watch(
  () => [props.modelValue, props.deviceKey] as const,
  async ([open, deviceKey]) => {
    if (!open) return
    try {
      server.value = await getConnection(deviceKey)
    } catch {
      // 保留缺省值：其余参数仍然有用，不因此挡住对话框
    }
  },
  { immediate: true },
)
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('device.connection.titleOf', { protocol: protocolLabel(protocol) })"
    width="min(640px, 92vw)"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <template v-if="protocol === 'COAP'">
      <el-alert v-if="!coap" type="info" :title="$t('device.connection.coapOff')" :closable="false" show-icon data-test="coap-off" />
      <template v-else>
        <p class="note">{{ $t('device.connection.coapNote') }}</p>
        <el-descriptions :column="1" border data-test="coap-connection">
          <el-descriptions-item :label="$t('device.connection.httpUrl')">POST {{ coap.url }}</el-descriptions-item>
          <el-descriptions-item v-if="server.coapTlsPort" :label="$t('device.connection.plainPort')">{{ server.coapPort }}</el-descriptions-item>
          <el-descriptions-item :label="$t('device.connection.coapReply')">{{ $t('device.connection.coapReplyValue') }}</el-descriptions-item>
        </el-descriptions>
        <p class="label">{{ $t('device.connection.httpExample') }}</p>
        <pre class="payload">{{ coap.example }}</pre>
      </template>
    </template>
    <template v-else-if="protocol !== 'HTTP'">
    <el-descriptions :column="1" border>
      <el-descriptions-item :label="$t('device.connection.address')">{{ info.host }}</el-descriptions-item>
      <el-descriptions-item v-if="server.tlsPort" :label="$t('device.connection.tlsPort')">{{ server.tlsPort }}</el-descriptions-item>
      <el-descriptions-item
        v-if="server.port"
        :label="server.tlsPort ? $t('device.connection.plainPort') : $t('device.connection.port')"
      >{{ server.port }}</el-descriptions-item>
      <el-descriptions-item label="clientId">{{ info.clientId }}</el-descriptions-item>
      <el-descriptions-item label="username">{{ info.username }}</el-descriptions-item>
      <el-descriptions-item label="password">{{ $t('device.connection.passwordHint') }}</el-descriptions-item>
      <el-descriptions-item :label="$t('device.connection.publishTopic')">{{ info.topic }}</el-descriptions-item>
    </el-descriptions>
    <p class="label">{{ $t('device.connection.payloadExample') }}</p>
    <pre class="payload">{{ info.payloadExample }}</pre>
    </template>
    <template v-else>
    <p class="note">{{ $t('device.connection.httpNote') }}</p>
    <el-descriptions :column="1" border data-test="http-connection">
      <el-descriptions-item :label="$t('device.connection.httpUrl')">POST {{ httpUrl }}</el-descriptions-item>
      <el-descriptions-item :label="$t('device.connection.httpAuth')">{{ $t('device.connection.httpAuthValue') }}</el-descriptions-item>
    </el-descriptions>
    <p class="label">{{ $t('device.connection.httpExample') }}</p>
    <pre class="payload">{{ httpExample }}</pre>
    </template>
    <template #footer>
      <el-button type="primary" @click="emit('update:modelValue', false)">{{ $t('common.close') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.note {
  margin: 0 0 var(--cd-space-2);
  color: var(--cd-text-muted);
}
.label {
  margin: var(--cd-space-4) 0 var(--cd-space-1);
  color: var(--cd-text-muted);
}
.payload {
  margin: 0;
  padding: var(--cd-space-3);
  overflow-x: auto;
  background: var(--el-fill-color-light);
  border-radius: var(--cd-radius-sm);
}
</style>

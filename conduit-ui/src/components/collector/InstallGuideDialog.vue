<script setup lang="ts">
/** 采集程序的安装说明（V1.1-B）：配置文件按当前网关填好，只差密钥（平台不保存明文，界面拿不到）。 */
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getConnection } from '@/api/devices'
import type { DeviceView } from '@/api/types'
import { t } from '@/i18n'
import { copyText } from '@/utils/clipboard'

const props = defineProps<{ modelValue: boolean; device: DeviceView }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean] }>()

const server = ref<{ host: string | null; port: number | null; tlsPort: number | null }>({ host: null, port: 1883, tlsPort: null })

watch(
  () => props.modelValue,
  async (open) => {
    if (!open) return
    try {
      server.value = await getConnection(props.device.deviceKey)
    } catch {
      // 用缺省端口与当前主机名，仍然可用
    }
  },
  { immediate: true },
)

const config = computed(() => {
  const s = server.value
  return [
    `COLLECTOR_MQTT_HOST=${s.host ?? window.location.hostname}`,
    `COLLECTOR_MQTT_PORT=${s.tlsPort ?? s.port ?? 1883}`,
    ...(s.tlsPort ? ['COLLECTOR_MQTT_TLS=true'] : []),
    `COLLECTOR_PRODUCT_KEY=${props.device.productKey}`,
    `COLLECTOR_DEVICE_KEY=${props.device.deviceKey}`,
    `COLLECTOR_DEVICE_SECRET=<${t('device.connection.secretPlaceholder')}>`,
  ].join('\n')
})

async function copy() {
  if (await copyText(config.value)) ElMessage.success(t('common.copied'))
  else ElMessage.warning(t('common.copyFailed'))
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t('collector.install.title')"
    width="min(640px, 94vw)"
    @update:model-value="(v: boolean) => emit('update:modelValue', v)"
  >
    <ol class="steps">
      <li>{{ $t('collector.install.step1') }}</li>
      <li>
        {{ $t('collector.install.step2') }}
        <pre class="code">{{ config }}</pre>
        <el-button size="small" @click="copy">{{ $t('common.copy') }}</el-button>
      </li>
      <li>{{ $t('collector.install.step3') }}</li>
      <li>{{ $t('collector.install.step4') }}</li>
    </ol>
    <p class="cd-muted">{{ $t('collector.install.note') }}</p>
  </el-dialog>
</template>

<style scoped>
.steps {
  margin: 0;
  padding-left: 1.4em;
  line-height: 1.8;
}
.code {
  margin: var(--cd-space-2) 0;
  padding: var(--cd-space-3);
  overflow-x: auto;
  background: var(--el-fill-color-light);
  border-radius: var(--cd-radius-sm);
}
</style>

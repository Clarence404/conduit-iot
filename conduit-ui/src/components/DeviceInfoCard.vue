<script setup lang="ts">
/**
 * 设备信息卡（设备详情页顶部）：图标、名称、在线状态、启用状态标签；下方一行为所属产品（链接）、设备 Key（可复制）、
 * 最后上报（相对时间）、创建日期；右侧「连接参数」「编辑」按钮分别发出 connection、edit；canEdit 为 false（只读身份、已退役设备）时不显示「编辑」。
 * V0.4-D：在线状态旁，经网关在线（onlineVia = gateway:… 或网关不可见时的 gateway）时标「经网关」，不带网关名与链接；信息行有「接入方式」：实际用的协议（V1.1-D），已绑定网关的另写「经网关 X 接入」（X 链接到网关详情）；与产品上选的不同时下方提示。
 * 状态标签含 V0.4-B 的「已退役」（灰色描边）；默认插槽 actions-extra 放在按钮区末尾（详情页的「更多」菜单）。
 */
import { computed } from 'vue'
import { ElMessage } from 'element-plus'
import { Connection, Cpu, DocumentCopy, Edit } from '@element-plus/icons-vue'
import type { DeviceView } from '@/api/types'
import { copyText } from '@/utils/clipboard'
import { deviceStatusMeta } from '@/utils/deviceFilters'
import { formatDateTime } from '@/utils/format'
import { hiddenGatewayText, isOnlineViaGateway } from '@/utils/gateway'
import { deviceProtocol, isCollected, isConnectionless, protocolDiffers, protocolLabel } from '@/utils/protocol'
import { t } from '@/i18n'
import OnlineDot from './OnlineDot.vue'
import RelativeTime from './RelativeTime.vue'

const props = withDefaults(defineProps<{ device: DeviceView; productName: string | null; canEdit?: boolean }>(), {
  canEdit: true,
})
const emit = defineEmits<{ connection: []; edit: [] }>()

/** 创建日期 yyyy-MM-dd */
const createdDate = computed(() => formatDateTime(props.device.createdAt).slice(0, 10))

/** 经网关在线（而不是设备自己连 MQTT） */
const viaGateway = computed(() => isOnlineViaGateway(props.device.onlineVia))

const protocol = computed(() => deviceProtocol(props.device))
/** 由采集程序读取的设备自己不连平台，没有连接参数 */
const connectable = computed(() => !isCollected(props.device.productProtocol))

/** 复制设备 Key 到剪贴板并提示结果 */
async function copyKey() {
  if (await copyText(props.device.deviceKey)) {
    ElMessage.success(t('common.copied'))
  } else {
    ElMessage.warning(t('common.copyFailed'))
  }
}
</script>

<template>
  <div class="info-card cd-panel">
    <div class="icon"><el-icon :size="28"><Cpu /></el-icon></div>
    <div class="body">
      <div class="title-row">
        <h2 class="name">{{ device.name }}</h2>
        <OnlineDot :online="device.online" />
        <el-tag v-if="device.online && viaGateway" data-test="via-gateway" type="warning" size="small" disable-transitions>{{ $t('deviceDetail.viaGateway') }}</el-tag>
        <el-tag :type="deviceStatusMeta(device.status).tagType" :effect="deviceStatusMeta(device.status).effect" size="small">
          {{ deviceStatusMeta(device.status).label }}
        </el-tag>
      </div>
      <div class="meta">
        <span>
          {{ $t('deviceDetail.productPrefix') }}<router-link :to="{ name: 'product-detail', params: { productKey: device.productKey } }">
            {{ productName ?? device.productKey }}
          </router-link>
        </span>
        <span>
          {{ $t('deviceDetail.keyPrefix') }}<code>{{ device.deviceKey }}</code>
          <el-button link type="primary" :icon="DocumentCopy" :aria-label="$t('deviceDetail.copyKey')" @click="copyKey" />
        </span>
        <span data-test="access-info">
          {{ $t('deviceDetail.accessPrefix') }}{{ protocolLabel(protocol) }}<template v-if="device.gatewayKey || device.hasGateway">{{ $t('deviceDetail.accessSeparator') }}</template><i18n-t v-if="device.gatewayKey" keypath="deviceDetail.viaGatewayNamed" scope="global"><template #gateway><router-link :to="{ name: 'device-detail', params: { deviceKey: device.gatewayKey } }">{{ device.gatewayName ?? device.gatewayKey }}</router-link></template></i18n-t><template v-else-if="device.hasGateway">{{ hiddenGatewayText() }}</template>
        </span>
        <span>{{ $t('deviceDetail.lastReportPrefix') }}<RelativeTime :value="device.lastReportAt" /></span>
        <span>{{ $t('deviceDetail.createdPrefix', { date: createdDate }) }}</span>
      </div>
      <p v-if="protocolDiffers(device)" class="note warn" data-test="protocol-differs">
        {{ $t('deviceDetail.protocolDiffers', { actual: protocolLabel(device.protocol), chosen: protocolLabel(device.productProtocol) }) }}
      </p>
      <p v-if="isConnectionless(protocol)" class="note" data-test="protocol-limits">{{ $t('deviceDetail.httpHint', { protocol: protocolLabel(protocol) }) }}</p>
    </div>
    <div class="actions">
      <el-button v-if="connectable" :icon="Connection" @click="emit('connection')">{{ $t('deviceDetail.connection') }}</el-button>
      <el-button v-if="canEdit" type="primary" :icon="Edit" @click="emit('edit')">{{ $t('common.edit') }}</el-button>
      <slot name="actions-extra" />
    </div>
  </div>
</template>

<style scoped>
.note {
  font-size: 13px;
  margin: var(--cd-space-2) 0 0;
  color: var(--cd-text-muted);
}
.note.warn {
  color: var(--el-color-warning-dark-2);
}
.info-card {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-4);
}
.icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 52px;
  height: 52px;
  border-radius: var(--cd-radius-lg);
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
}
.body {
  flex: 1;
  min-width: 240px;
}
.title-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--cd-space-3);
}
.name {
  margin: 0;
  font-size: 20px;
}
.meta {
  display: flex;
  flex-wrap: wrap;
  gap: var(--cd-space-1) var(--cd-space-5);
  margin-top: var(--cd-space-2);
  color: var(--cd-text-muted);
  font-size: 13px;
}
.actions {
  display: flex;
  gap: var(--cd-space-2);
}
</style>

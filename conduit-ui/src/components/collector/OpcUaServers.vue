<script setup lang="ts">
/** 网关的 OPC UA 连接列表（V1.1-C）：状态、加密与登录方式、用它的设备数。证书变了时可直接查看并重新信任。 */
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import { opcuaApi, type CollectorView, type ServerView } from '@/api/collector'
import { problemMessage } from '@/api/errors'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { opcuaError, opcuaHint, SECURITY_LABELS } from '@/utils/opcua'
import OpcUaServerDialog from './OpcUaServerDialog.vue'

const props = defineProps<{ gatewayKey: string; view: CollectorView; canManage: boolean }>()
const emit = defineEmits<{ saved: [view: CollectorView]; changed: [] }>()

const visible = ref(false)
const selected = ref<ServerView | null>(null)

function open(server: ServerView | null) {
  selected.value = server
  visible.value = true
}

/** 需要重新确认证书 */
const certificateProblem = (s: ServerView) => s.error === 'SERVER_CERT_CHANGED' || s.error === 'SERVER_CERT_UNTRUSTED'

async function remove(s: ServerView) {
  try {
    await confirmAction(t('collector.opcua.servers.deleteConfirm', { name: s.name }), t('collector.opcua.servers.deleteTitle'), { type: 'warning' })
  } catch {
    return
  }
  try {
    await opcuaApi.deleteServer(props.gatewayKey, s.id)
    ElMessage.success(t('collector.opcua.servers.deleted'))
    emit('changed')
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}
</script>

<template>
  <section class="servers">
    <div class="title">
      <strong>{{ $t('collector.opcua.servers.title') }}</strong>
      <el-button v-if="canManage" size="small" :icon="Plus" @click="open(null)">{{ $t('collector.opcua.servers.add') }}</el-button>
    </div>
    <el-alert
      v-if="view.opcuaServers.length && view.reportedAt && !view.features.includes('opcua')"
      type="warning"
      :title="$t('collector.opcua.servers.tooOld')"
      :closable="false"
      show-icon
      class="alert"
    />
    <el-table v-if="view.opcuaServers.length" :data="view.opcuaServers" size="small" data-test="opcua-servers">
      <el-table-column prop="name" :label="$t('collector.opcua.servers.name')" min-width="140" />
      <el-table-column :label="$t('collector.opcua.servers.url')" min-width="240">
        <template #default="{ row }">
          {{ row.url }}
          <div class="cd-muted">
            {{ SECURITY_LABELS[(row as ServerView).security] }} ·
            {{ row.account ? $t('collector.opcua.servers.account', { name: row.account }) : $t('collector.opcua.servers.anonymous') }}
          </div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('collector.opcua.servers.status')" min-width="220">
        <template #default="{ row }">
          <template v-if="!row.deviceCount">
            <span class="cd-muted">{{ $t('collector.opcua.servers.unused') }}</span>
          </template>
          <template v-else-if="row.error">
            <el-tag type="danger" size="small" disable-transitions>{{ opcuaError(row.error) }}</el-tag>
            <div class="cd-muted">{{ opcuaHint(row.error) }}</div>
          </template>
          <el-tag v-else-if="row.connected" type="success" size="small" disable-transitions>{{ $t('collector.opcua.servers.connected') }}</el-tag>
          <span v-else class="cd-muted">{{ $t('collector.opcua.servers.waiting') }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="deviceCount" :label="$t('collector.opcua.servers.devices')" width="80" />
      <el-table-column v-if="canManage" :label="$t('common.actions')" width="190" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="open(row)">{{ certificateProblem(row) ? $t('collector.opcua.servers.certificate') : $t('common.edit') }}</el-button>
          <el-button link type="danger" @click="remove(row)">{{ $t('common.delete') }}</el-button>
        </template>
      </el-table-column>
    </el-table>
    <OpcUaServerDialog v-model="visible" :gateway-key="gatewayKey" :server="selected" @saved="emit('saved', $event)" />
  </section>
</template>

<style scoped>
.servers {
  margin-bottom: var(--cd-space-4);
}
.title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: var(--cd-space-2);
}
.alert {
  margin-bottom: var(--cd-space-2);
}
</style>

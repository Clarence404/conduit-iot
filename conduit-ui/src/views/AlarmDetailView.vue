<script setup lang="ts">
/**
 * 告警详情（V0.5-B spec 7，路由 /alarms/:id）：头部（规则名、级别、状态、确认按钮）、基本信息（设备、产品、站点、开启 / 恢复 / 确认）、
 * 时间线（按时间升序：开启、恢复、确认、关闭、系统备注）与通知记录（来自发件箱）。邮件通道未配置时在通知记录上方提示：通知已记录但不会发送。
 * 确认按钮只在调用者有行级 canAck 且告警尚未确认时显示。范围外 / 不存在返回 404 时显示空状态。每 10 秒刷新（页面隐藏即暂停）。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { getAlarm, type AlarmDetail } from '@/api/alarms'
import { problemMessage } from '@/api/errors'
import { ElMessage } from 'element-plus'
import { EVENT_LABELS, NOTIFY_EVENT_LABELS, NOTIFY_STATUS_META, RULE_TYPE_LABELS, eventText } from '@/utils/alarm'
import { formatDateTime } from '@/utils/format'
import { createRequestSeq } from '@/utils/requestSeq'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { usePermission } from '@/composables/usePermission'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmStateTag from '@/components/alarm/AlarmStateTag.vue'
import AckDialog from '@/components/alarm/AckDialog.vue'

const props = defineProps<{ id: string }>()
const { setName } = useBreadcrumb()
const { canAckAlarm } = usePermission()

const detail = ref<AlarmDetail | null>(null)
const loaded = ref(false)
const notFound = ref(false)
const ackVisible = ref(false)
const seq = createRequestSeq()

/** 时间线按时间升序（接口顺序不作依赖） */
const events = computed(() => [...(detail.value?.events ?? [])].sort((a, b) => Date.parse(a.at) - Date.parse(b.at)))
const canAck = computed(() => canAckAlarm.value && Boolean(detail.value?.alarm.canAck) && detail.value?.alarm.ackedAt === null)

/** 加载详情；旧请求的迟到响应丢弃，404 显示空状态 */
async function load() {
  const token = seq.next()
  try {
    const d = await getAlarm(Number(props.id))
    if (!seq.isLatest(token)) return
    detail.value = d
    notFound.value = false
    setName(d.alarm.ruleName)
  } catch (e) {
    if (!seq.isLatest(token)) return
    if ((e as { response?: { status?: number } })?.response?.status === 404) {
      notFound.value = true
      detail.value = null
    } else if (!loaded.value) {
      ElMessage.error(problemMessage(e))
    }
  } finally {
    if (seq.isLatest(token)) loaded.value = true
  }
}

const poller = createVisiblePoller(async () => {
  if (!ackVisible.value) await load()
}, 10_000)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())
watch(() => props.id, () => void load())
</script>

<template>
  <div>
    <el-skeleton v-if="!loaded" :rows="6" animated />
    <el-empty v-else-if="!detail" :description="notFound ? '告警不存在或无权查看' : '加载失败'">
      <el-button type="primary" @click="load">重试</el-button>
    </el-empty>
    <template v-else>
      <PageHeader :title="detail.alarm.ruleName">
        <template #subtitle>
          <AlarmSeverityTag :severity="detail.alarm.severity" />
          <AlarmStateTag class="gap" :state="detail.alarm.state" />
          <span class="gap cd-muted">{{ RULE_TYPE_LABELS[detail.alarm.ruleType] ?? detail.alarm.ruleType }}<template v-if="detail.alarm.ruleId === null">（规则已删除）</template></span>
        </template>
        <template #actions>
          <el-button v-if="canAck" data-test="ack" type="primary" @click="ackVisible = true">确认告警</el-button>
        </template>
      </PageHeader>

      <div class="cd-panel section">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="设备">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: detail.alarm.deviceKey }, query: { tab: 'alarms' } }">
              {{ detail.alarm.deviceName ?? detail.alarm.deviceKey }}
            </router-link>
            <span class="cd-muted"> {{ detail.alarm.deviceKey }}</span>
          </el-descriptions-item>
          <el-descriptions-item label="产品 / 站点">
            {{ detail.alarm.productName ?? detail.alarm.productKey }}<template v-if="detail.alarm.siteName"> · {{ detail.alarm.siteName }}</template>
          </el-descriptions-item>
          <el-descriptions-item label="开启">{{ formatDateTime(detail.alarm.openedAt) }}</el-descriptions-item>
          <el-descriptions-item label="开启说明">{{ detail.alarm.openMessage ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="恢复">{{ detail.alarm.recoveredAt ? formatDateTime(detail.alarm.recoveredAt) : '尚未恢复' }}</el-descriptions-item>
          <el-descriptions-item label="恢复原因">{{ detail.alarm.recoverReason ?? '—' }}</el-descriptions-item>
          <el-descriptions-item label="确认">
            <template v-if="detail.alarm.ackedAt">{{ detail.alarm.ackedByName ?? '' }} {{ formatDateTime(detail.alarm.ackedAt) }}</template>
            <template v-else>未确认</template>
          </el-descriptions-item>
          <el-descriptions-item label="确认备注">{{ detail.alarm.ackNote || '—' }}</el-descriptions-item>
        </el-descriptions>
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">时间线</h3>
        <el-timeline>
          <el-timeline-item
            v-for="(e, i) in events"
            :key="i"
            data-test="event"
            :data-kind="e.kind"
            :timestamp="formatDateTime(e.at)"
            placement="top"
          >
            <strong>{{ EVENT_LABELS[e.kind] ?? e.kind }}</strong>
            <span v-if="e.actorName" class="cd-muted">（{{ e.actorName }}）</span>
            <div>{{ eventText(e) }}</div>
            <div v-if="e.note" class="cd-muted">备注：{{ e.note }}</div>
          </el-timeline-item>
        </el-timeline>
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">通知记录</h3>
        <el-alert
          v-if="!detail.channelConfigured"
          data-test="channel-warning"
          type="warning"
          :closable="false"
          show-icon
          title="邮件通道未配置：通知已记录，但不会发送"
        />
        <el-table :data="detail.notifications" row-key="createdAt">
          <el-table-column label="事件" width="110">
            <template #default="{ row }"><span data-test="notification">{{ NOTIFY_EVENT_LABELS[row.event as keyof typeof NOTIFY_EVENT_LABELS] ?? row.event }}</span></template>
          </el-table-column>
          <el-table-column label="状态" width="100">
            <template #default="{ row }">
              <el-tag :type="NOTIFY_STATUS_META[row.status as keyof typeof NOTIFY_STATUS_META]?.type" disable-transitions>
                {{ NOTIFY_STATUS_META[row.status as keyof typeof NOTIFY_STATUS_META]?.label ?? row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" width="170">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="发送时间" width="170">
            <template #default="{ row }">{{ row.sentAt ? formatDateTime(row.sentAt) : '—' }}</template>
          </el-table-column>
          <el-table-column label="尝试次数" width="90" prop="attempts" />
          <el-table-column label="最近错误" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.lastError ?? '—' }}</template>
          </el-table-column>
          <template #empty><el-empty description="没有通知记录" :image-size="60" /></template>
        </el-table>
      </div>

      <AckDialog v-model="ackVisible" :ids="[detail.alarm.id]" @acked="load" />
    </template>
  </div>
</template>

<style scoped>
.section {
  margin-bottom: var(--cd-space-4);
}
.section-title {
  margin: 0 0 var(--cd-space-3);
  font-size: 15px;
}
.gap {
  margin-left: var(--cd-space-2);
}
</style>

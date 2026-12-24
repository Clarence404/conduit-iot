<script setup lang="ts">
/**
 * 告警详情（V0.5-B spec 7，路由 /alarms/:id）：头部（规则名、级别、状态、确认按钮）、基本信息（设备、产品、站点、开启 / 恢复 / 确认）、
 * 时间线（按时间升序：开启、恢复、确认、关闭、系统备注）与通知记录（来自发件箱）。邮件通道未配置时在通知记录上方提示：通知已记录但不会发送。
 * 确认按钮只在调用者有行级 canAck 且告警尚未确认时显示。范围外 / 不存在返回 404 时显示空状态。每 10 秒刷新（页面隐藏即暂停，对话框打开时跳过）。
 * V0.6-B（spec 3.7）：头部「指派」（未关闭时，单条候选人、含「取消指派」）、「关闭」（未关闭时，备注必填，说明条件仍满足时需先恢复才会再告警）、
 * 「重新打开」（仅已关闭时，备注必填）；基本信息增加指派人与关闭人，恢复原因 MANUAL 显示「手工关闭」；时间线四种新事件带中文与图标，
 * 评论按纯文本显示；时间线下方评论框。只读身份或行级 canAck 为假时隐藏全部处理操作与评论框。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { getAlarm, type AlarmDetail } from '@/api/alarms'
import { problemMessage } from '@/api/errors'
import { ElMessage } from 'element-plus'
import {
  EVENT_ICONS,
  EVENT_LABELS,
  EVENT_TYPES,
  NOTIFY_EVENT_LABELS,
  NOTIFY_STATUS_META,
  RULE_TYPE_LABELS,
  eventText,
  recoverReasonText,
  userLabel,
} from '@/utils/alarm'
import { formatDateTime } from '@/utils/format'
import { createRequestSeq } from '@/utils/requestSeq'
import { useBreadcrumb } from '@/composables/useBreadcrumb'
import { usePermission } from '@/composables/usePermission'
import { createVisiblePoller } from '@/composables/usePolling'
import PageHeader from '@/components/PageHeader.vue'
import AlarmSeverityTag from '@/components/alarm/AlarmSeverityTag.vue'
import AlarmStateTag from '@/components/alarm/AlarmStateTag.vue'
import AckDialog from '@/components/alarm/AckDialog.vue'
import AlarmAssignDialog from '@/components/alarm/AlarmAssignDialog.vue'
import AlarmHandleDialog from '@/components/alarm/AlarmHandleDialog.vue'
import AlarmCommentBox from '@/components/alarm/AlarmCommentBox.vue'
import { useLocaleRef } from '@/i18n'

/** 英文文字更长：部分列宽与表单标签宽在英文界面下加宽（中文布局不变） */
const locale = useLocaleRef()

const props = defineProps<{ id: string }>()
const { setName } = useBreadcrumb()
const { canAckAlarm } = usePermission()

const detail = ref<AlarmDetail | null>(null)
const loaded = ref(false)
const notFound = ref(false)
const ackVisible = ref(false)
const assignVisible = ref(false)
const handleVisible = ref(false)
const handleMode = ref<'close' | 'reopen'>('close')
const seq = createRequestSeq()

/** 时间线按时间升序（接口顺序不作依赖） */
const events = computed(() => [...(detail.value?.events ?? [])].sort((a, b) => Date.parse(a.at) - Date.parse(b.at)))
/** 能否处理这条告警（确认 / 指派 / 关闭 / 重新打开 / 评论）：身份有 alarm.ack 且行级 canAck */
const canHandle = computed(() => canAckAlarm.value && Boolean(detail.value?.alarm.canAck))
const closed = computed(() => detail.value?.alarm.state === 'CLOSED')
const canAck = computed(() => canHandle.value && detail.value?.alarm.ackedAt === null)

/** 打开关闭或重新打开对话框 */
function openHandle(mode: 'close' | 'reopen') {
  handleMode.value = mode
  handleVisible.value = true
}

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
  if (!ackVisible.value && !assignVisible.value && !handleVisible.value) await load()
}, 10_000)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())
// 说明与时间线由服务端按语言给出，切换语言后重新取
watch([() => props.id, locale], () => void load())
</script>

<template>
  <div>
    <el-skeleton v-if="!loaded" :rows="6" animated />
    <el-empty v-else-if="!detail" :description="$t(notFound ? 'alarm.detail.notFound' : 'alarm.detail.loadFailed')">
      <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
    </el-empty>
    <template v-else>
      <PageHeader :title="detail.alarm.ruleName">
        <template #subtitle>
          <AlarmSeverityTag :severity="detail.alarm.severity" />
          <AlarmStateTag class="gap" :state="detail.alarm.state" :closed-by-name="detail.alarm.closedByName" />
          <span class="gap cd-muted">{{ RULE_TYPE_LABELS[detail.alarm.ruleType] ?? detail.alarm.ruleType }}<template v-if="detail.alarm.ruleId === null">{{ $t('alarm.detail.ruleDeleted') }}</template></span>
        </template>
        <template #actions>
          <template v-if="canHandle">
            <el-button v-if="!closed" data-test="assign" @click="assignVisible = true">{{ $t('alarm.detail.assign') }}</el-button>
            <el-button v-if="!closed" data-test="close" @click="openHandle('close')">{{ $t('alarm.detail.close') }}</el-button>
            <el-button v-if="closed" data-test="reopen" @click="openHandle('reopen')">{{ $t('alarm.detail.reopen') }}</el-button>
          </template>
          <el-button v-if="canAck" data-test="ack" type="primary" @click="ackVisible = true">{{ $t('alarm.detail.ack') }}</el-button>
        </template>
      </PageHeader>

      <div class="cd-panel section">
        <el-descriptions :column="2" border>
          <el-descriptions-item :label="$t('alarm.column.device')">
            <router-link :to="{ name: 'device-detail', params: { deviceKey: detail.alarm.deviceKey }, query: { tab: 'alarms' } }">
              {{ detail.alarm.deviceName ?? detail.alarm.deviceKey }}
            </router-link>
            <span class="cd-muted"> {{ detail.alarm.deviceKey }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.productSite')">
            {{ detail.alarm.productName ?? detail.alarm.productKey }}<template v-if="detail.alarm.siteName"> · {{ detail.alarm.siteName }}</template>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.opened')">{{ formatDateTime(detail.alarm.openedAt) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.openMessage')">{{ detail.alarm.openMessage ?? '—' }}</el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.recovered')">{{ detail.alarm.recoveredAt ? formatDateTime(detail.alarm.recoveredAt) : $t('alarm.detail.notRecovered') }}</el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.recoverReason')">{{ recoverReasonText(detail.alarm.recoverReason) }}</el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.column.ack')">
            <template v-if="detail.alarm.ackedAt">{{ detail.alarm.ackedByName ?? '' }} {{ formatDateTime(detail.alarm.ackedAt) }}</template>
            <template v-else>{{ $t('alarm.list.unacked') }}</template>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.ackNote')">{{ detail.alarm.ackNote || '—' }}</el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.column.assignee')">
            <span data-test="assignee">{{ userLabel(detail.alarm.assignee) }}</span>
            <span v-if="detail.alarm.assignee && detail.alarm.assignedAt" class="cd-muted"> {{ formatDateTime(detail.alarm.assignedAt) }}</span>
          </el-descriptions-item>
          <el-descriptions-item :label="$t('alarm.detail.closed')">
            <template v-if="detail.alarm.closedAt">
              {{ formatDateTime(detail.alarm.closedAt) }}<template v-if="detail.alarm.closedByName">{{ $t('alarm.detail.closedManuallyBy', { name: detail.alarm.closedByName }) }}</template>
            </template>
            <template v-else>{{ $t('alarm.detail.notClosed') }}</template>
          </el-descriptions-item>
        </el-descriptions>
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">{{ $t('alarm.detail.timeline') }}</h3>
        <el-timeline>
          <el-timeline-item
            v-for="(e, i) in events"
            :key="i"
            data-test="event"
            :data-kind="e.kind"
            :timestamp="formatDateTime(e.at)"
            :icon="EVENT_ICONS[e.kind]"
            :type="EVENT_TYPES[e.kind]"
            size="large"
            placement="top"
          >
            <strong>{{ EVENT_LABELS[e.kind] ?? e.kind }}</strong>
            <span v-if="e.actorName" class="cd-muted">{{ $t('alarm.detail.actor', { name: e.actorName }) }}</span>
            <div v-if="e.kind === 'COMMENT'" class="comment-text" data-test="comment-text">{{ e.note }}</div>
            <template v-else>
              <div v-if="eventText(e)">{{ eventText(e) }}</div>
              <div v-if="e.note" class="cd-muted">{{ $t('alarm.detail.note', { note: e.note }) }}</div>
            </template>
          </el-timeline-item>
        </el-timeline>
        <AlarmCommentBox v-if="canHandle" :alarm-id="detail.alarm.id" @commented="load" />
      </div>

      <div class="cd-panel section">
        <h3 class="section-title">{{ $t('alarm.detail.notifications') }}</h3>
        <el-alert
          v-if="!detail.channelConfigured"
          data-test="channel-warning"
          type="warning"
          :closable="false"
          show-icon
          :title="$t('alarm.detail.channelMissing')"
        />
        <el-table :data="detail.notifications">
          <el-table-column :label="$t('alarm.detail.notifyEvent')" :width="locale === 'en' ? 190 : 110">
            <template #default="{ row }"><span data-test="notification">{{ NOTIFY_EVENT_LABELS[row.event as keyof typeof NOTIFY_EVENT_LABELS] ?? row.event }}</span></template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" width="100">
            <template #default="{ row }">
              <el-tag :type="NOTIFY_STATUS_META[row.status as keyof typeof NOTIFY_STATUS_META]?.type" disable-transitions>
                {{ NOTIFY_STATUS_META[row.status as keyof typeof NOTIFY_STATUS_META]?.label ?? row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column :label="$t('alarm.detail.createdAt')" width="170">
            <template #default="{ row }">{{ formatDateTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column :label="$t('alarm.detail.sentAt')" width="170">
            <template #default="{ row }">{{ row.sentAt ? formatDateTime(row.sentAt) : '—' }}</template>
          </el-table-column>
          <el-table-column :label="$t('alarm.detail.attempts')" width="90" prop="attempts" />
          <el-table-column :label="$t('alarm.detail.lastError')" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">{{ row.lastError ?? '—' }}</template>
          </el-table-column>
          <template #empty><el-empty :description="$t('alarm.detail.noNotifications')" :image-size="60" /></template>
        </el-table>
      </div>

      <AckDialog v-model="ackVisible" :ids="[detail.alarm.id]" @acked="load" />
      <AlarmAssignDialog v-if="assignVisible" v-model="assignVisible" :ids="[detail.alarm.id]" @done="load" />
      <AlarmHandleDialog v-model="handleVisible" :mode="handleMode" :ids="[detail.alarm.id]" @done="load" />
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
.comment-text {
  white-space: pre-wrap;
  word-break: break-word;
}
.gap {
  margin-left: var(--cd-space-2);
}
</style>

<script setup lang="ts">
/**
 * 推送记录抽屉（V0.7-B）：时间、事件、设备、结果与失败原因、次数、耗时；按结果筛选，每页 20 条；展开一行看发出的报文（打开时才取）。
 * 失败与已放弃的可以重新发送，另有「重新发送全部失败的」；停用的推送不能重发。有待发送的记录且抽屉打开时每 5 秒刷新。
 */
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { problemMessage } from '@/api/errors'
import { webhookApi, type Delivery, type DeliveryStatus, type Webhook } from '@/api/webhooks'
import { createVisiblePoller } from '@/composables/usePolling'
import { useTable } from '@/composables/useTable'
import { t } from '@/i18n'
import { formatDateTime } from '@/utils/format'
import { PAGE_SIZES } from '@/utils/pagination'
import { pushErrorText, pushEventText } from '@/utils/push'

const props = defineProps<{ modelValue: boolean; webhook: Webhook | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; changed: [] }>()

const STATUS: DeliveryStatus[] = ['PENDING', 'SENT', 'FAILED', 'ABANDONED']
const TAG = { PENDING: 'warning', SENT: 'success', FAILED: 'danger', ABANDONED: 'info' } as const
const status = ref<DeliveryStatus | ''>('')
const errorText = ref('')
/** 已取回的报文：记录 id → 格式化后的正文 */
const bodies = reactive<Record<number, string>>({})
const working = ref(false)

const { items, total, page, size, loading, failed, load, search, onSizeChange, onPageChange } = useTable<Delivery>(
  (p, s) =>
    props.webhook
      ? webhookApi.deliveries(props.webhook.id, { ...(status.value ? { status: status.value } : {}), page: p, size: s })
      : Promise.resolve({ items: [], total: 0, page: 1, size: s }),
  { errorMessage: (e) => (errorText.value = problemMessage(e)) },
)
const title = computed(() => t('push.deliveries.title', { name: props.webhook?.name ?? '' }))

const poller = createVisiblePoller(async () => {
  if (props.modelValue && items.value.some((d) => d.status === 'PENDING')) await load()
}, 5000)

watch(
  // 分别监听：父页面定时刷新会换成新对象，id 不变时不得重置筛选与页码
  [() => props.modelValue, () => props.webhook?.id],
  ([open]) => {
    poller.stop()
    if (!open) return
    status.value = ''
    size.value = 20
    Object.keys(bodies).forEach((k) => delete bodies[Number(k)])
    void search()
    poller.start()
  },
  { immediate: true },
)
onBeforeUnmount(() => poller.dispose())

/** 展开时取报文；尚未生成（还没发过）时写明 */
async function expand(row: Delivery): Promise<void> {
  if (!props.webhook || (bodies[row.id] && bodies[row.id] !== t('push.deliveries.noBody'))) return
  try {
    const { body } = await webhookApi.delivery(props.webhook.id, row.id)
    bodies[row.id] = body ? JSON.stringify(JSON.parse(body), null, 2) : t('push.deliveries.noBody')
  } catch (e) {
    ElMessage.error(problemMessage(e))
  }
}

/** 重新发送一条，或（不给行时）全部失败的 */
async function resend(row?: Delivery): Promise<void> {
  if (!props.webhook) return
  working.value = true
  try {
    if (row) {
      await webhookApi.resend(props.webhook.id, row.id)
      ElMessage.success(t('push.deliveries.resent', { n: 1 }))
    } else {
      const { count } = await webhookApi.resendFailed(props.webhook.id)
      ElMessage.success(t('push.deliveries.resent', { n: count }))
    }
    await load()
    emit('changed')
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    working.value = false
  }
}

/** 下次尝试时间：只在重试排期中显示；推送异常时不按单条排期（见列表的下次试探），已过的也不显示 */
function nextAttempt(row: Delivery): string | null {
  if (!row.nextAttemptAt || !row.attempts || props.webhook?.health === 'ABNORMAL') return null
  return Date.parse(row.nextAttemptAt) > Date.now() ? row.nextAttemptAt : null
}

/** 能否重发：推送启用，且记录已失败或已放弃；测试消息不重发 */
function canResend(row: Delivery): boolean {
  return Boolean(props.webhook?.enabled) && row.event !== 'test' && (row.status === 'FAILED' || row.status === 'ABANDONED')
}
</script>

<template>
  <el-drawer :model-value="modelValue" :title="title" size="1000px" @update:model-value="(v: boolean) => emit('update:modelValue', v)">
    <div class="toolbar">
      <el-select v-model="status" data-test="delivery-status" clearable :placeholder="$t('push.deliveries.allStatus')" class="status" @change="search">
        <el-option v-for="s in STATUS" :key="s" :value="s" :label="$t(`push.deliveryStatus.${s}`)" />
      </el-select>
      <el-button :loading="loading" @click="load">{{ $t('common.refresh') }}</el-button>
      <el-button v-if="webhook?.enabled" data-test="resend-failed" :disabled="!webhook.failed" :loading="working" @click="resend()">
        {{ $t('push.deliveries.resendFailed') }}
      </el-button>
    </div>
    <el-table v-loading="loading" :data="items" row-key="id" @expand-change="expand">
      <el-table-column type="expand">
        <template #default="{ row }"><pre class="body" data-test="delivery-body">{{ bodies[row.id] ?? '…' }}</pre></template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.time')" width="165">
        <template #default="{ row }">{{ formatDateTime(row.occurredAt) }}</template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.event')" width="120">
        <template #default="{ row }">{{ pushEventText(row.event) }}</template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.device')" min-width="130">
        <template #default="{ row }">{{ row.subject ?? '—' }}</template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.result')" min-width="170">
        <template #default="{ row }">
          <el-tag :type="TAG[row.status as DeliveryStatus]" size="small" disable-transitions>{{ $t(`push.deliveryStatus.${row.status as DeliveryStatus}`) }}</el-tag>
          <div v-if="row.error" class="cd-muted reason">{{ pushErrorText(row.error, row.httpStatus) }}</div>
          <div v-if="nextAttempt(row)" class="cd-muted reason">{{ $t('push.deliveries.next', { time: formatDateTime(nextAttempt(row)!) }) }}</div>
        </template>
      </el-table-column>
      <el-table-column :label="$t('push.deliveries.attempts')" prop="attempts" width="80" />
      <el-table-column :label="$t('push.deliveries.duration')" width="90">
        <template #default="{ row }">{{ row.durationMs === null ? '—' : `${row.durationMs} ms` }}</template>
      </el-table-column>
      <el-table-column :label="$t('common.actions')" width="100" fixed="right">
        <template #default="{ row }">
          <el-button v-if="canResend(row)" data-test="resend" link type="primary" :disabled="working" @click="resend(row)">{{ $t('push.deliveries.resend') }}</el-button>
        </template>
      </el-table-column>
      <template #empty>
        <el-empty v-if="failed" :description="errorText">
          <el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button>
        </el-empty>
        <el-empty v-else :description="$t('push.deliveries.empty')" />
      </template>
    </el-table>
    <el-pagination
      v-model:current-page="page"
      v-model:page-size="size"
      class="cd-pager"
      layout="total, sizes, prev, pager, next"
      :page-sizes="PAGE_SIZES"
      :total="total"
      @current-change="onPageChange"
      @size-change="onSizeChange"
    />
  </el-drawer>
</template>

<style scoped>
.toolbar {
  display: flex;
  gap: var(--cd-space-2);
  margin-bottom: var(--cd-space-3);
}
.status {
  width: 160px;
}
.reason {
  font-size: 12px;
  line-height: 1.5;
}
.body {
  margin: 0;
  padding: var(--cd-space-2) var(--cd-space-4);
  overflow-x: auto;
  background: var(--el-fill-color-light);
}
</style>

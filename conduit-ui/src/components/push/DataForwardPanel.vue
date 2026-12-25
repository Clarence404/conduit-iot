<script setup lang="ts">
/**
 * 数据推送页的「数据转发」标签（V0.7-B 第二批）：每租户最多 5 个，不分页；「新建」在页头，由页面调用 open(null)。
 * 列：名称、方式与目标（HTTP 只显示主机名）、转发内容（产品、测点、范围）、状态（失败原因、积压与下次试探）、近 24 小时条数、操作。
 * 页面可见时每 10 秒刷新。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { ArrowDown } from '@element-plus/icons-vue'
import { dataForwardApi, type DataForward } from '@/api/dataForwards'
import { problemMessage } from '@/api/errors'
import type { PushHealth } from '@/api/webhooks'
import DataForwardDialog from '@/components/push/DataForwardDialog.vue'
import ForwardBatchesDrawer from '@/components/push/ForwardBatchesDrawer.vue'
import WebhookSecretDialog from '@/components/push/WebhookSecretDialog.vue'
import { createVisiblePoller } from '@/composables/usePolling'
import { intlLocale, t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'
import { forwardErrorText, forwardTarget } from '@/utils/push'

const MAX = 5
const TAG: Record<PushHealth, 'success' | 'warning' | 'danger' | 'info'> = {
  UNUSED: 'info',
  NORMAL: 'success',
  FAILING: 'warning',
  ABNORMAL: 'danger',
  DISABLED: 'info',
}
type Command = 'enable' | 'disable' | 'rotate' | 'remove'

const items = ref<DataForward[]>([])
const loaded = ref(false)
const error = ref('')
/** 正在操作的转发，避免重复点击 */
const busy = ref<number | null>(null)
const dialogOpen = ref(false)
const editing = ref<DataForward | null>(null)
const secret = ref({ value: '', rotated: false })
const recordsOpen = ref(false)
const recordsId = ref<number | null>(null)
const recordsOf = computed(() => items.value.find((f) => f.id === recordsId.value) ?? null)

const count = (n: number) => n.toLocaleString(intlLocale())

async function load(): Promise<void> {
  try {
    items.value = await dataForwardApi.list()
    error.value = ''
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    loaded.value = true
  }
}
const poller = createVisiblePoller(load, 10_000)
onMounted(() => poller.start())
onBeforeUnmount(() => poller.dispose())

function open(f: DataForward | null): void {
  editing.value = f
  dialogOpen.value = true
}

function onCreated(value: string | null): void {
  if (value) secret.value = { value, rotated: false }
  void load()
}

function showRecords(f: DataForward): void {
  recordsId.value = f.id
  recordsOpen.value = true
}

/** 执行一个操作并刷新，失败提示原因 */
async function run(f: DataForward, action: () => Promise<unknown>): Promise<void> {
  busy.value = f.id
  try {
    await action()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value = null
    await load()
  }
}

function test(f: DataForward): Promise<void> {
  return run(f, async () => {
    const r = await dataForwardApi.test(f.id)
    if (r.ok) ElMessage.success(t('forward.testOk', { ms: r.durationMs }))
    else ElMessage.error(t('push.testFailed', { reason: forwardErrorText(r.error, r.httpStatus) }))
  })
}

/** 「更多」里的操作，除启用外都先确认 */
async function more(f: DataForward, command: Command): Promise<void> {
  if (command !== 'enable') {
    try {
      await confirmAction(t(`forward.confirm.${command}`, { name: f.name }), t(`push.${command}`), { type: 'warning' })
    } catch {
      return
    }
  }
  await run(f, async () => {
    if (command === 'enable') await dataForwardApi.enable(f.id)
    else if (command === 'disable') await dataForwardApi.disable(f.id)
    else if (command === 'remove') await dataForwardApi.remove(f.id)
    else secret.value = { value: (await dataForwardApi.rotateSecret(f.id)).secret, rotated: true }
  })
}

/** 供页头的「新建」使用 */
defineExpose({ open, full: computed(() => items.value.length >= MAX) })
</script>

<template>
  <div>
    <el-card shadow="never">
      <el-skeleton v-if="!loaded" :rows="4" animated />
      <template v-else>
        <el-alert v-if="error && items.length" :title="error" type="error" :closable="false" show-icon class="error" />
        <el-table :data="items" row-key="id">
          <el-table-column :label="$t('common.name')" min-width="130" prop="name" />
          <el-table-column :label="$t('forward.target')" min-width="190">
            <template #default="{ row }">
              <el-tag size="small" type="info" disable-transitions>{{ $t(`forward.typeName.${(row as DataForward).type}`) }}</el-tag>
              <span class="target">{{ forwardTarget(row) }}</span>
              <div v-if="row.topic" class="cd-muted small">{{ row.topic }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('forward.content')" min-width="160">
            <template #default="{ row }">
              {{ row.productKey ? (row.productName ?? row.productKey) : $t('forward.allProducts') }}
              <div class="cd-muted small">
                {{ row.properties.length ? $t('forward.points', { n: row.properties.length }) : $t('forward.allPoints') }} ·
                {{ row.scope.type === 'TENANT' ? $t('org.tenantWide') : (row.scope.name ?? row.scope.code) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" min-width="200">
            <template #default="{ row }">
              <el-tag :type="TAG[row.health as PushHealth]" size="small" disable-transitions data-test="forward-health">{{ $t(`push.health.${row.health as PushHealth}`) }}</el-tag>
              <span v-if="row.pending" class="cd-muted small waiting">{{ $t('forward.pending', { n: count(row.pending) }) }}</span>
              <div v-if="row.lastError && row.enabled" class="cd-muted small">{{ forwardErrorText(row.lastError, row.lastHttpStatus) }}</div>
              <div v-if="row.health === 'ABNORMAL' && row.nextProbeAt" class="cd-muted small">{{ $t('push.nextProbe', { time: formatDateTime(row.nextProbeAt) }) }}</div>
              <div v-if="row.health === 'ABNORMAL' && row.oldestPendingAt" class="cd-muted small">{{ $t('forward.oldest', { time: formatDateTime(row.oldestPendingAt) }) }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('forward.day')" min-width="130">
            <template #default="{ row }">
              {{ $t('forward.sent', { n: count(row.sent) }) }}
              <div v-if="row.failed" class="small failed">{{ $t('forward.failed', { n: count(row.failed) }) }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" width="270" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" data-test="forward-test" :loading="busy === row.id" @click="test(row)">{{ $t('push.test') }}</el-button>
              <el-button link type="primary" data-test="forward-records" @click="showRecords(row)">{{ $t('forward.records') }}</el-button>
              <el-button link type="primary" data-test="forward-edit" @click="open(row)">{{ $t('common.edit') }}</el-button>
              <el-dropdown trigger="click" @command="(c: Command) => more(row, c)">
                <el-button link type="primary" class="more">{{ $t('push.more') }}<el-icon><ArrowDown /></el-icon></el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="row.enabled" command="disable">{{ $t('push.disable') }}</el-dropdown-item>
                    <el-dropdown-item v-else command="enable">{{ $t('push.enable') }}</el-dropdown-item>
                    <el-dropdown-item v-if="row.type === 'HTTP'" command="rotate">{{ $t('push.rotate') }}</el-dropdown-item>
                    <el-dropdown-item command="remove" divided>{{ $t('push.remove') }}</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="error" :description="error"><el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button></el-empty>
            <el-empty v-else :description="$t('forward.empty')"><el-button type="primary" @click="open(null)">{{ $t('forward.create') }}</el-button></el-empty>
          </template>
        </el-table>
      </template>
    </el-card>
    <DataForwardDialog v-model="dialogOpen" :forward="editing" @created="onCreated" @saved="load" />
    <WebhookSecretDialog :secret="secret.value" :rotated="secret.rotated" @close="secret = { value: '', rotated: false }" />
    <ForwardBatchesDrawer v-model="recordsOpen" :forward="recordsOf" @changed="load" />
  </div>
</template>

<style scoped>
.small {
  font-size: 12px;
  line-height: 1.5;
}
.target {
  margin-left: var(--cd-space-2);
  word-break: break-all;
}
.waiting {
  margin-left: var(--cd-space-2);
}
.failed {
  color: var(--el-color-danger);
}
.more {
  margin-left: 12px;
  vertical-align: middle;
}
.error {
  margin-bottom: var(--cd-space-3);
}
</style>

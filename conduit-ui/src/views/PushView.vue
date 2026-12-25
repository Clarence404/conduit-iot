<script setup lang="ts">
/**
 * 数据推送页（V0.7-B，菜单「系统管理 → 数据推送」，需要租户级 push.manage）：每租户最多 10 个，不分页。
 * 列：名称、地址（只显示主机名）、推送内容、范围、状态（异常 / 失败时写明原因与等待条数）、最近一次、操作（测试、推送记录、编辑、更多）。
 * 新建与重新生成密钥后弹出只显示一次的签名密钥。页面可见时每 10 秒刷新。
 */
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { ArrowDown, Plus, Reading } from '@element-plus/icons-vue'
import { problemMessage } from '@/api/errors'
import { webhookApi, type PushHealth, type Webhook, type WebhookSecret } from '@/api/webhooks'
import PageHeader from '@/components/PageHeader.vue'
import RelativeTime from '@/components/RelativeTime.vue'
import DeliveriesDrawer from '@/components/push/DeliveriesDrawer.vue'
import WebhookDialog from '@/components/push/WebhookDialog.vue'
import WebhookSecretDialog from '@/components/push/WebhookSecretDialog.vue'
import { createVisiblePoller } from '@/composables/usePolling'
import { t } from '@/i18n'
import { confirmAction } from '@/utils/confirm'
import { formatDateTime } from '@/utils/format'
import { pushContentText, pushErrorText, pushHost } from '@/utils/push'

const MAX = 10
const TAG: Record<PushHealth, 'success' | 'warning' | 'danger' | 'info'> = {
  UNUSED: 'info',
  NORMAL: 'success',
  FAILING: 'warning',
  ABNORMAL: 'danger',
  DISABLED: 'info',
}

const router = useRouter()
const items = ref<Webhook[]>([])
const loaded = ref(false)
const error = ref('')
/** 正在操作的推送，避免重复点击 */
const busy = ref<number | null>(null)

const dialogOpen = ref(false)
const editing = ref<Webhook | null>(null)
const secret = ref({ value: '', rotated: false })
const recordsOpen = ref(false)
const recordsId = ref<number | null>(null)
const recordsOf = computed(() => items.value.find((w) => w.id === recordsId.value) ?? null)

async function load(): Promise<void> {
  try {
    items.value = await webhookApi.list()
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

function open(w: Webhook | null): void {
  editing.value = w
  dialogOpen.value = true
}

function onCreated(result: WebhookSecret): void {
  secret.value = { value: result.secret, rotated: false }
  void load()
}

function showRecords(w: Webhook): void {
  recordsId.value = w.id
  recordsOpen.value = true
}

/** 执行一个操作并刷新，失败提示原因 */
async function run(w: Webhook, action: () => Promise<unknown>): Promise<void> {
  busy.value = w.id
  try {
    await action()
  } catch (e) {
    ElMessage.error(problemMessage(e))
  } finally {
    busy.value = null
    await load()
  }
}

function test(w: Webhook): Promise<void> {
  return run(w, async () => {
    const r = await webhookApi.test(w.id)
    if (r.ok) ElMessage.success(t('push.testOk', { status: r.httpStatus ?? '', ms: r.durationMs }))
    else ElMessage.error(t('push.testFailed', { reason: pushErrorText(r.error, r.httpStatus) }))
  })
}

/** 「更多」里的操作，除启用外都先确认 */
async function more(w: Webhook, command: 'enable' | 'disable' | 'rotate' | 'remove'): Promise<void> {
  if (command !== 'enable') {
    try {
      await confirmAction(t(`push.confirm.${command}`, { name: w.name }), t(`push.${command}`), { type: 'warning' })
    } catch {
      return
    }
  }
  await run(w, async () => {
    if (command === 'enable') await webhookApi.enable(w.id)
    else if (command === 'disable') await webhookApi.disable(w.id)
    else if (command === 'remove') await webhookApi.remove(w.id)
    else secret.value = { value: (await webhookApi.rotateSecret(w.id)).secret, rotated: true }
  })
}
</script>

<template>
  <div>
    <PageHeader :title="$t('push.title')" :subtitle="$t('push.subtitle')">
      <template #actions>
        <el-button :icon="Reading" data-test="push-guide" @click="router.push({ name: 'access', query: { tab: 'api' } })">{{ $t('push.guide') }}</el-button>
        <el-button type="primary" :icon="Plus" data-test="push-create" :disabled="items.length >= MAX" @click="open(null)">{{ $t('push.create') }}</el-button>
      </template>
    </PageHeader>
    <el-card shadow="never">
      <el-skeleton v-if="!loaded" :rows="4" animated />
      <template v-else>
        <el-alert v-if="error && items.length" :title="error" type="error" :closable="false" show-icon class="error" />
        <el-table :data="items" row-key="id">
          <el-table-column :label="$t('common.name')" min-width="140" prop="name" />
          <el-table-column :label="$t('push.url')" min-width="170">
            <template #default="{ row }">{{ pushHost(row.url) }}</template>
          </el-table-column>
          <el-table-column :label="$t('push.content')" min-width="170">
            <template #default="{ row }">
              {{ pushContentText(row) }}
              <div v-if="row.severities.length" class="cd-muted small">
                {{ row.severities.map((s: 'CRITICAL' | 'MAJOR' | 'MINOR') => $t(`push.severityName.${s}`)).join($t('common.listSeparator')) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('push.scope')" min-width="110">
            <template #default="{ row }">{{ row.scope.type === 'TENANT' ? $t('org.tenantWide') : (row.scope.name ?? row.scope.code) }}</template>
          </el-table-column>
          <el-table-column :label="$t('common.status')" min-width="190">
            <template #default="{ row }">
              <el-tag :type="TAG[row.health as PushHealth]" size="small" disable-transitions data-test="push-health">{{ $t(`push.health.${row.health as PushHealth}`) }}</el-tag>
              <span v-if="row.pending" class="cd-muted small waiting">{{ $t('push.waiting', { n: row.pending }) }}</span>
              <div v-if="row.lastError && row.enabled" class="cd-muted small">{{ pushErrorText(row.lastError, row.lastHttpStatus) }}</div>
              <div v-if="row.health === 'ABNORMAL' && row.nextProbeAt" class="cd-muted small">{{ $t('push.nextProbe', { time: formatDateTime(row.nextProbeAt) }) }}</div>
            </template>
          </el-table-column>
          <el-table-column :label="$t('push.lastResult')" width="120">
            <template #default="{ row }"><RelativeTime :value="row.lastResultAt" /></template>
          </el-table-column>
          <el-table-column :label="$t('common.actions')" width="270" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" data-test="push-test" :loading="busy === row.id" @click="test(row)">{{ $t('push.test') }}</el-button>
              <el-button link type="primary" data-test="push-records" @click="showRecords(row)">{{ $t('push.records') }}</el-button>
              <el-button link type="primary" data-test="push-edit" @click="open(row)">{{ $t('common.edit') }}</el-button>
              <el-dropdown trigger="click" @command="(c: 'enable' | 'disable' | 'rotate' | 'remove') => more(row, c)">
                <el-button link type="primary" class="more" data-test="push-more">{{ $t('push.more') }}<el-icon><ArrowDown /></el-icon></el-button>
                <template #dropdown>
                  <el-dropdown-menu>
                    <el-dropdown-item v-if="row.enabled" command="disable">{{ $t('push.disable') }}</el-dropdown-item>
                    <el-dropdown-item v-else command="enable">{{ $t('push.enable') }}</el-dropdown-item>
                    <el-dropdown-item command="rotate">{{ $t('push.rotate') }}</el-dropdown-item>
                    <el-dropdown-item command="remove" divided>{{ $t('push.remove') }}</el-dropdown-item>
                  </el-dropdown-menu>
                </template>
              </el-dropdown>
            </template>
          </el-table-column>
          <template #empty>
            <el-empty v-if="error" :description="error"><el-button type="primary" @click="load">{{ $t('common.retry') }}</el-button></el-empty>
            <el-empty v-else :description="$t('push.empty')"><el-button type="primary" @click="open(null)">{{ $t('push.create') }}</el-button></el-empty>
          </template>
        </el-table>
      </template>
    </el-card>
    <WebhookDialog v-model="dialogOpen" :webhook="editing" @created="onCreated" @saved="load" />
    <WebhookSecretDialog :secret="secret.value" :rotated="secret.rotated" @close="secret = { value: '', rotated: false }" />
    <DeliveriesDrawer v-model="recordsOpen" :webhook="recordsOf" @changed="load" />
  </div>
</template>

<style scoped>
.small {
  font-size: 12px;
  line-height: 1.5;
}
.waiting {
  margin-left: var(--cd-space-2);
}
.more {
  margin-left: 12px;
  vertical-align: middle;
}
.error {
  margin-bottom: var(--cd-space-3);
}
</style>

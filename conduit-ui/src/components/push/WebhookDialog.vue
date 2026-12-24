<script setup lang="ts">
/**
 * 数据推送新建 / 编辑对话框（V0.7-B）：名称、地址、推送内容三项、告警级别（不选 = 全部，只对告警有效）、范围（全租户 / 项目 / 站点）、
 * 可选的 Authorization 请求头。已保存的 Authorization 不回显：编辑时可「保持不变 / 更换 / 清除」；换了主机时服务端要求重填。
 * 新建成功把签名密钥交给父组件显示（只出现一次）；409 WEBHOOK_VERSION_CONFLICT 时提示并通知父组件刷新。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { problemMessage } from '@/api/errors'
import type { OrgRef } from '@/api/types'
import { webhookApi, type PushSeverity, type Webhook, type WebhookInput, type WebhookSecret } from '@/api/webhooks'
import OrgTreeSelect from '@/components/org/OrgTreeSelect.vue'
import { t } from '@/i18n'
import { isPushUrl } from '@/utils/push'

const props = defineProps<{ modelValue: boolean; webhook: Webhook | null }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; created: [result: WebhookSecret]; saved: [] }>()

const form = reactive({
  name: '',
  url: '',
  onAlarm: true,
  onHandling: false,
  onPresence: false,
  severities: [] as PushSeverity[],
  scope: { type: 'TENANT' } as OrgRef | null,
  authMode: 'keep' as 'keep' | 'replace' | 'clear',
  authorization: '',
})
const saving = ref(false)
const error = ref('')

const visible = computed({ get: () => props.modelValue, set: (v) => emit('update:modelValue', v) })
/** 编辑且已有 Authorization 时才让选保持 / 更换 / 清除 */
const hasStored = computed(() => props.webhook?.hasAuthorization ?? false)

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    const w = props.webhook
    error.value = ''
    Object.assign(form, {
      name: w?.name ?? '',
      url: w?.url ?? '',
      onAlarm: w?.onAlarm ?? true,
      onHandling: w?.onHandling ?? false,
      onPresence: w?.onPresence ?? false,
      severities: [...(w?.severities ?? [])],
      scope: w && w.scope.type !== 'TENANT' ? { type: w.scope.type, code: w.scope.code ?? '' } : { type: 'TENANT' },
      authMode: w?.hasAuthorization ? 'keep' : 'replace',
      authorization: '',
    })
  },
  { immediate: true },
)

/** 就地校验，返回第一条问题 */
function problem(): string {
  const length = [...form.name.trim()].length
  if (length < 1 || length > 64) return t('push.dialog.nameInvalid')
  if (!isPushUrl(form.url.trim())) return t('push.dialog.urlInvalid')
  if (!form.onAlarm && !form.onHandling && !form.onPresence) return t('push.dialog.contentRequired')
  if (!form.scope) return t('push.dialog.scopeRequired')
  if (hasStored.value && form.authMode === 'replace' && !form.authorization.trim()) return t('push.dialog.authorizationRequired')
  return ''
}

function input(): WebhookInput {
  const s = form.scope
  const body: WebhookInput = {
    name: form.name.trim(),
    url: form.url.trim(),
    onAlarm: form.onAlarm,
    onHandling: form.onHandling,
    onPresence: form.onPresence,
    severities: form.onAlarm || form.onHandling ? form.severities : [],
    scope: s?.type === 'PROJECT' ? { projectCode: s.code ?? '' } : s?.type === 'SITE' ? { siteCode: s.code ?? '' } : { type: 'TENANT' },
  }
  if (form.authMode === 'clear') body.authorization = ''
  else if (form.authMode === 'replace' && form.authorization.trim()) body.authorization = form.authorization.trim()
  if (props.webhook) body.expectedVersion = props.webhook.version
  return body
}

async function save(): Promise<void> {
  error.value = problem()
  if (error.value) return
  saving.value = true
  try {
    if (props.webhook) {
      await webhookApi.update(props.webhook.id, input())
      ElMessage.success(t('common.saved'))
      emit('saved')
    } else {
      emit('created', await webhookApi.create(input()))
    }
    visible.value = false
  } catch (e) {
    error.value = problemMessage(e)
  } finally {
    saving.value = false
  }
}

defineExpose({ form })
</script>

<template>
  <el-dialog v-model="visible" :title="webhook ? $t('push.dialog.edit') : $t('push.create')" width="620px" :close-on-click-modal="false" append-to-body>
    <el-form label-width="130px" @submit.prevent>
      <el-form-item :label="$t('common.name')" required>
        <el-input v-model="form.name" data-test="push-name" maxlength="64" :placeholder="$t('push.dialog.namePlaceholder')" />
      </el-form-item>
      <el-form-item :label="$t('push.url')" required>
        <el-input v-model="form.url" data-test="push-url" maxlength="1024" placeholder="https://" />
        <div class="cd-muted hint">{{ $t('push.dialog.urlHint') }}</div>
      </el-form-item>
      <el-form-item :label="$t('push.content')" required>
        <div class="checks">
          <el-checkbox v-model="form.onAlarm" data-test="push-alarm">{{ $t('push.onAlarm') }}</el-checkbox>
          <el-checkbox v-model="form.onHandling" data-test="push-handling">{{ $t('push.dialog.handling') }}</el-checkbox>
          <el-checkbox v-model="form.onPresence" data-test="push-presence">{{ $t('push.onPresence') }}</el-checkbox>
        </div>
      </el-form-item>
      <el-form-item v-if="form.onAlarm || form.onHandling" :label="$t('push.severity')">
        <el-checkbox-group v-model="form.severities">
          <el-checkbox value="CRITICAL">{{ $t('push.severityName.CRITICAL') }}</el-checkbox>
          <el-checkbox value="MAJOR">{{ $t('push.severityName.MAJOR') }}</el-checkbox>
          <el-checkbox value="MINOR">{{ $t('push.severityName.MINOR') }}</el-checkbox>
        </el-checkbox-group>
        <div class="cd-muted hint">{{ $t('push.dialog.severityHint') }}</div>
      </el-form-item>
      <el-form-item :label="$t('push.scope')" required>
        <OrgTreeSelect v-model="form.scope" :levels="['PROJECT', 'SITE']" allow-tenant />
      </el-form-item>
      <el-form-item label="Authorization">
        <el-radio-group v-if="hasStored" v-model="form.authMode" data-test="auth-mode">
          <el-radio value="keep">{{ $t('push.dialog.authKeep') }}</el-radio>
          <el-radio value="replace">{{ $t('push.dialog.authReplace') }}</el-radio>
          <el-radio value="clear">{{ $t('push.dialog.authClear') }}</el-radio>
        </el-radio-group>
        <el-input v-if="form.authMode === 'replace'" v-model="form.authorization" data-test="push-authorization" autocomplete="off" maxlength="2048" placeholder="Bearer …" />
        <div class="cd-muted hint">{{ $t('push.dialog.authHint') }}</div>
      </el-form-item>
      <el-alert v-if="error" data-test="push-error" :title="error" type="error" :closable="false" show-icon />
    </el-form>
    <template #footer>
      <el-button @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button type="primary" data-test="push-save" :loading="saving" @click="save">{{ $t('common.save') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.checks {
  display: flex;
  flex-direction: column;
}
.hint {
  width: 100%;
  font-size: 12px;
  line-height: 1.6;
}
</style>

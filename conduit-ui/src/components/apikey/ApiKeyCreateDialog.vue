<script setup lang="ts">
/**
 * 创建 API 密钥对话框（V0.7-A spec 11）：名称、访问级别（单选，附两条说明）、限流（1～列表给出的 maxRateLimit 次/秒）、
 * 有效期（30 天 / 90 天 / 1 年 / 2 年 / 不过期，缺省 1 年；「不过期」提交 expiresInDays: null）。
 * 成功后切到结果视图：完整密钥只读输入框、复制按钮与「只显示一次」的警告；关闭（按钮、右上角、Esc）前确认。
 * 完整密钥只存在本组件的局部状态里，关闭即清空，不进 store / localStorage。
 * 接口错误停留在表单，经 apiKeyErrorMessage 显示原因。
 * platform 为 true 时创建平台密钥（平台密钥页）：有效期 7 / 30 / 60 / 90 天（缺省 30，没有「不过期」）、缺省 10 次/秒，「完整」的说明写明能做与不能做的事。
 * 显隐通过 modelValue / update:modelValue 由父组件控制；创建成功发出 created（密钥视图），父组件据此刷新列表。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { createApiKey, type ApiKey, type ApiKeyAccess } from '@/api/apiKeys'
import { createPlatformApiKey } from '@/api/platformApiKeys'
import { apiKeyErrorMessage } from '@/utils/apiKeyErrors'
import { copyText } from '@/utils/clipboard'
import { t, useLocaleRef } from '@/i18n'
import { confirmAction } from '@/utils/confirm'

const props = defineProps<{ modelValue: boolean; maxRateLimit: number; platform?: boolean }>()
const emit = defineEmits<{ 'update:modelValue': [value: boolean]; created: [key: ApiKey] }>()

/** 缺省限流（与服务端 conduit.api.default-rate-limit 一致），不超过上限 */
const DEFAULT_RATE_LIMIT = 20
/** 平台密钥的缺省限流（与服务端 PlatformApiKeyService 一致） */
const PLATFORM_RATE_LIMIT = 10
/** 名称最多码点数 */
const NAME_MAX = 64

/** 有效期选项：值为天数，'never' 表示不过期 */
const EXPIRES_OPTIONS: readonly { value: number | 'never'; key: string }[] = [
  { value: 30, key: 'apiKey.days30' },
  { value: 90, key: 'apiKey.days90' },
  { value: 365, key: 'apiKey.year1' },
  { value: 730, key: 'apiKey.year2' },
  { value: 'never', key: 'apiKey.neverExpires' },
]

/** 平台密钥的有效期选项：最长 90 天，没有不过期 */
const PLATFORM_EXPIRES_OPTIONS: readonly { value: number; key: string }[] = [
  { value: 7, key: 'platformKey.days7' },
  { value: 30, key: 'apiKey.days30' },
  { value: 60, key: 'platformKey.days60' },
  { value: 90, key: 'apiKey.days90' },
]

const expiresOptions = computed(() => (props.platform ? PLATFORM_EXPIRES_OPTIONS : EXPIRES_OPTIONS))

const locale = useLocaleRef()

/** 限流上限：至少 1 */
const rateMax = computed(() => Math.max(1, props.maxRateLimit))

/** 一份新表单（缺省只读；租户密钥 20 次/秒、1 年，平台密钥 10 次/秒、30 天） */
function blankForm(): { name: string; access: ApiKeyAccess; rateLimit: number; expires: number | 'never' } {
  const rate = props.platform ? PLATFORM_RATE_LIMIT : DEFAULT_RATE_LIMIT
  return { name: '', access: 'READ_ONLY', rateLimit: Math.min(rate, rateMax.value), expires: props.platform ? 30 : 365 }
}

const form = reactive(blankForm())
/** 表单错误（本地校验或接口错误的文案） */
const error = ref('')
const submitting = ref(false)
/** 创建成功后的完整密钥；非空即显示结果视图 */
const token = ref('')

/** 每次打开都从空表单开始，并清掉上一次的密钥 */
watch(
  () => props.modelValue,
  (open) => {
    if (open) {
      Object.assign(form, blankForm())
      error.value = ''
      token.value = ''
    }
  },
)

/** 本地校验名称：去首尾空白后 1～64 码点、不含控制字符；通过返回空串 */
function validateName(name: string): string {
  if (!name) return t('apiKey.nameRequired')
  if ([...name].length > NAME_MAX) return t('apiKey.nameTooLong', { max: NAME_MAX })
  // eslint-disable-next-line no-control-regex
  if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(name)) return t('apiKey.nameControl')
  return ''
}

/** 校验后提交；成功切到结果视图并发出 created，失败停留在表单显示原因 */
async function submit(): Promise<void> {
  const name = form.name.trim()
  error.value = validateName(name)
  if (error.value) return
  submitting.value = true
  try {
    const res = await (props.platform ? createPlatformApiKey : createApiKey)({
      name,
      access: form.access,
      rateLimit: form.rateLimit,
      expiresInDays: form.expires === 'never' ? null : form.expires,
    })
    token.value = res.token
    emit('created', res.key)
  } catch (e) {
    error.value = apiKeyErrorMessage(e)
  } finally {
    submitting.value = false
  }
}

/** 复制完整密钥并提示结果 */
async function copy(): Promise<void> {
  if (await copyText(token.value)) {
    ElMessage.success(t('common.copied'))
  } else {
    ElMessage.warning(t('common.copyFailed'))
  }
}

/** 关闭并清空密钥 */
function close(): void {
  token.value = ''
  emit('update:modelValue', false)
}

/** 请求关闭：结果视图先确认（密钥关闭后无法再查看），表单视图直接关闭 */
async function requestClose(): Promise<void> {
  if (token.value) {
    try {
      await confirmAction(t('apiKey.closeConfirm'), t('common.close'), {
        type: 'warning',
        confirmButtonText: t('apiKey.closeButton'),
        cancelButtonText: t('apiKey.back'),
      })
    } catch {
      return
    }
  }
  close()
}

defineExpose({ form, error, token, submit, requestClose })
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="$t(token ? 'apiKey.createdTitle' : platform ? 'platformKey.createTitle' : 'apiKey.createTitle')"
    width="560px"
    :close-on-click-modal="false"
    :before-close="() => void requestClose()"
  >
    <template v-if="token">
      <el-alert type="warning" :closable="false" show-icon :title="$t('apiKey.onceWarning')" />
      <div class="token-row">
        <div data-test="token" class="token"><el-input :model-value="token" readonly /></div>
        <el-button data-test="copy" @click="copy">{{ $t('common.copy') }}</el-button>
      </div>
    </template>
    <template v-else>
      <el-alert v-if="error" data-test="form-error" type="error" :closable="false" show-icon :title="error" class="form-error" />
      <el-form :label-width="locale === 'en' ? '110px' : '88px'" @submit.prevent="submit">
        <el-form-item :label="$t('common.name')" required>
          <el-input data-test="name" v-model="form.name" :maxlength="NAME_MAX" show-word-limit :placeholder="$t(platform ? 'platformKey.namePlaceholder' : 'apiKey.namePlaceholder')" />
        </el-form-item>
        <el-form-item :label="$t('apiKey.access')" required>
          <el-radio-group v-model="form.access" data-test="access">
            <el-radio value="READ_ONLY">{{ $t('apiKey.readOnly') }}</el-radio>
            <el-radio value="FULL">{{ $t(platform ? 'platformKey.full' : 'apiKey.full') }}</el-radio>
          </el-radio-group>
          <div class="hint">
            <div>{{ $t('apiKey.readOnlyHint') }}</div>
            <div data-test="full-hint">{{ $t(platform ? 'platformKey.fullHint' : 'apiKey.fullHint') }}</div>
          </div>
        </el-form-item>
        <el-form-item :label="$t('apiKey.rateLimit')">
          <el-input-number data-test="rate-limit" v-model="form.rateLimit" :min="1" :max="rateMax" :step="1" step-strictly />
          <span class="unit">{{ $t('apiKey.rateUnit', { max: rateMax }) }}</span>
        </el-form-item>
        <el-form-item :label="$t('apiKey.expiry')">
          <el-radio-group v-model="form.expires" data-test="expires">
            <el-radio-button v-for="o in expiresOptions" :key="String(o.value)" :value="o.value">{{ $t(o.key) }}</el-radio-button>
          </el-radio-group>
        </el-form-item>
      </el-form>
    </template>
    <template #footer>
      <template v-if="token">
        <el-button data-test="close" type="primary" @click="requestClose">{{ $t('apiKey.savedClose') }}</el-button>
      </template>
      <template v-else>
        <el-button @click="close">{{ $t('common.cancel') }}</el-button>
        <el-button data-test="submit" type="primary" :loading="submitting" @click="submit">{{ $t('apiKey.submit') }}</el-button>
      </template>
    </template>
  </el-dialog>
</template>

<style scoped>
.form-error {
  margin-bottom: var(--cd-space-3);
}
.hint {
  width: 100%;
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}
.unit {
  margin-left: 8px;
  color: var(--el-text-color-secondary);
}
.token-row {
  display: flex;
  gap: 8px;
  margin-top: var(--cd-space-3);
}
.token {
  flex: 1;
}
.token :deep(input) {
  font-family: var(--el-font-family-mono, ui-monospace, SFMono-Regular, Menlo, Consolas, monospace);
}
</style>

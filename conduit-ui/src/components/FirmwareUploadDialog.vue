<script setup lang="ts">
/**
 * 上传固件包对话框（V0.4-C spec 7；2026-12-07 改为「选中即上传」，见 2026-12-07-conduit-ota-staged-upload-design.md 第 6 节）。
 * - 选中文件立即开始上传（POST …/firmware/staging），进度条就在文件那一行下面：「正在上传：已传 X / Y」；
 *   文件发完后服务端还要逐块写库并计算 SHA-256，此时进度条转为不确定样式并提示「服务器校验中」；
 *   完成后显示「已上传 · 大小 · SHA-256 前 12 位」，失败显示原因与「重试」。上传期间可以照常填写版本等字段。
 *   选中后到浏览器报出第一个进度之间（浏览器读文件、终端安全软件扫描等，可能有一两秒），进度条以不确定样式滚动并提示
 *   「正在准备上传」，不让界面看起来没反应。
 * - 文件行有「移除」（上传中为「取消上传」）：中止上传、删除服务端暂存并清空所选文件，可重新选择。
 * - 上传中换文件：中止进行中的请求、删除上一份暂存，再上传新文件。取消 / 关闭对话框：中止上传并删除暂存（尽力而为，
 *   漏删的由服务端清扫在 24 小时后删除）。
 * - 「保存」只提交版本、校验值、签名、说明与暂存 id，服务端改一行即完成；文件未上传完成、版本为空或字段标红时
 *   按钮置灰，并在按钮旁说明原因。填写的 SHA-256 与上传结果不一致时就地提示（服务端仍会校验）。
 * - 成功后发出 uploaded（包视图）并关闭；失败显示原因（需额外说明的错误码见 otaErrorText，PACKAGE_VERSION_EXISTS、STAGING_NOT_FOUND 等），保留已填内容。
 */
import { computed, reactive, ref, watch } from 'vue'
import { firmwareApi } from '@/api/ota'
import { problemCode, problemMessage } from '@/api/errors'
import type { FirmwarePackageView, FirmwareStagingView } from '@/api/types'
import { formatBytes, MAX_PACKAGE_BYTES, otaErrorText, validSha256, validVersion, versionHint } from '@/utils/ota'
import { t, useLocaleRef } from '@/i18n'

/** 英文文字更长：部分列宽与表单标签宽在英文界面下加宽（中文布局不变） */
const locale = useLocaleRef()

const props = defineProps<{ productKey: string }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ uploaded: [pkg: FirmwarePackageView] }>()

/** 一次文件上传的状态；换文件即换一个新对象 */
interface Upload {
  file: File
  status: 'uploading' | 'done' | 'error'
  /** 0～100 */
  progress: number
  /** 浏览器已报出进度事件（之前处于「准备上传」） */
  sending: boolean
  result: FirmwareStagingView | null
  error: string
  controller: AbortController | null
}

const form = reactive({ version: '', sha256: '', sign: '', signAlg: '', description: '' })
const fileInput = ref<HTMLInputElement | null>(null)
/** 当前文件（前端校验未通过时 upload 为 null，只记文件用于提示） */
const file = ref<File | null>(null)
const upload = ref<Upload | null>(null)
const saving = ref(false)
const error = ref('')
/** 已保存的暂存 id：关闭对话框时不再删除 */
let savedId: number | null = null

const versionError = computed(() => (form.version.trim() && !validVersion(form.version.trim()) ? versionHint() : ''))
const fileError = computed(() => {
  if (!file.value) return ''
  if (file.value.size === 0) return t('firmware.upload.empty')
  if (file.value.size > MAX_PACKAGE_BYTES) return t('firmware.upload.tooLarge', { size: formatBytes(file.value.size) })
  return ''
})
const shaError = computed(() => {
  const sha = form.sha256.trim()
  if (!sha) return ''
  if (!validSha256(sha)) return t('firmware.upload.shaFormat')
  const actual = upload.value?.result?.sha256
  if (actual && actual !== sha.toLowerCase()) return t('firmware.upload.shaMismatch')
  return ''
})
const signAlgError = computed(() => (form.sign.trim() && !form.signAlg.trim() ? t('firmware.upload.signAlgRequired') : ''))

/** 文件已发完、在等服务端写库与校验 */
const verifying = computed(() => upload.value?.status === 'uploading' && upload.value.progress >= 100)
/** 已选中、浏览器还没报出任何进度 */
const preparing = computed(() => upload.value?.status === 'uploading' && !upload.value.sending)
/** 文件行下方的状态文字 */
const uploadText = computed(() => {
  const u = upload.value
  if (!u) return ''
  if (u.status === 'done' && u.result) {
    return t('firmware.upload.done', { size: formatBytes(u.result.size), sha: u.result.sha256.slice(0, 12) })
  }
  if (u.status === 'error') return t('firmware.upload.failed', { error: u.error })
  if (verifying.value) return t('firmware.upload.verifying', { size: formatBytes(u.file.size) })
  if (preparing.value) return t('firmware.upload.preparing', { size: formatBytes(u.file.size) })
  const sent = Math.round((u.file.size * u.progress) / 100)
  return t('firmware.upload.uploading', { sent: formatBytes(sent), total: formatBytes(u.file.size) })
})

/** 可以保存：文件已上传完成、版本已填且全部校验通过 */
const canSave = computed(
  () =>
    !saving.value &&
    upload.value?.status === 'done' &&
    !!form.version.trim() &&
    !versionError.value &&
    !shaError.value &&
    !signAlgError.value,
)
/** 「保存」不可用的原因（字段错误已在字段下提示，这里只补「缺什么」） */
const saveHint = computed(() => {
  if (saving.value) return ''
  if (!file.value) return t('firmware.upload.chooseFirst')
  if (fileError.value) return ''
  if (upload.value?.status === 'uploading') return t('firmware.upload.waitUpload')
  if (upload.value?.status === 'error') return t('firmware.upload.uploadFailed')
  if (!form.version.trim()) return t('firmware.upload.versionFirst')
  if (versionError.value || shaError.value || signAlgError.value) return t('firmware.upload.fixFields')
  return ''
})

/** 放弃当前上传：中止进行中的请求，删除已有的暂存（失败忽略，服务端清扫兜底） */
function abandon() {
  const u = upload.value
  upload.value = null
  if (!u) return
  u.controller?.abort()
  if (u.result && u.result.id !== savedId) {
    firmwareApi.discardStaging(props.productKey, u.result.id).catch(() => undefined)
  }
}

/** 开始上传 file：进度写入同一个 Upload 对象；上传期间被换掉（upload 已不是它）时，结果到达后立即删除 */
async function start(f: File) {
  const u: Upload = reactive({ file: f, status: 'uploading', progress: 0, sending: false, result: null, error: '', controller: new AbortController() })
  upload.value = u
  try {
    const result = await firmwareApi.stage(props.productKey, f, (p) => {
      u.sending = true
      u.progress = p
    }, u.controller!.signal)
    if (upload.value !== u) {
      firmwareApi.discardStaging(props.productKey, result.id).catch(() => undefined)
      return
    }
    u.result = result
    u.status = 'done'
  } catch (e) {
    if (upload.value !== u) return
    u.status = 'error'
    u.error = otaErrorText(problemCode(e)) ?? problemMessage(e)
  } finally {
    u.controller = null
  }
}

function onFileChange(event: Event) {
  abandon()
  error.value = ''
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
  if (file.value && !fileError.value) void start(file.value)
}

/** 移除所选文件：中止上传、删除暂存、清空文件选择 */
function removeFile() {
  abandon()
  file.value = null
  error.value = ''
  if (fileInput.value) fileInput.value.value = ''
}

/** 重试上传同一个文件 */
function retry() {
  if (!file.value) return
  abandon()
  void start(file.value)
}

/** 回到初始状态（打开时调用） */
function reset() {
  Object.assign(form, { version: '', sha256: '', sign: '', signAlg: '', description: '' })
  file.value = null
  upload.value = null
  saving.value = false
  error.value = ''
  savedId = null
  if (fileInput.value) fileInput.value.value = ''
}

watch(
  visible,
  (open) => {
    if (open) reset()
    else abandon()
  },
  { immediate: true },
)

/** 保存：只提交元数据；成功发出 uploaded 并关闭，失败显示原因 */
async function save() {
  const staged = upload.value?.result
  if (!canSave.value || !staged) return
  saving.value = true
  error.value = ''
  try {
    const pkg = await firmwareApi.create(props.productKey, staged.id, { ...form })
    savedId = staged.id
    emit('uploaded', pkg)
    visible.value = false
  } catch (e) {
    const code = problemCode(e)
    error.value = otaErrorText(code) ?? problemMessage(e)
    if (code === 'STAGING_NOT_FOUND') {
      // 暂存已过期或被清理：让用户重新选择文件
      upload.value = null
      file.value = null
      if (fileInput.value) fileInput.value.value = ''
    }
  } finally {
    saving.value = false
  }
}

/** 保存中不允许关闭；上传中可以关闭（会中止上传并删除暂存） */
function beforeClose(done: () => void) {
  if (!saving.value) done()
}
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="$t('firmware.packages.upload')"
    width="min(560px, 94vw)"
    :close-on-click-modal="false"
    :before-close="beforeClose"
  >
    <el-form :label-width="locale === 'en' ? '160px' : '96px'" @submit.prevent>
      <el-form-item :label="$t('firmware.upload.file')" required>
        <input ref="fileInput" type="file" :disabled="saving" @change="onFileChange" />
        <div v-if="fileError" data-test="file-error" class="field-error">{{ fileError }}</div>
        <div v-if="upload" data-test="file-upload" class="file-upload">
          <el-progress
            v-if="upload.status === 'uploading'"
            data-test="upload-progress"
            :percentage="verifying || preparing ? 100 : upload.progress"
            :indeterminate="verifying || preparing"
            :duration="2"
            :stroke-width="8"
          />
          <div
            data-test="upload-status"
            class="status"
            :class="{ 'is-done': upload.status === 'done', 'is-error': upload.status === 'error' }"
          >
            {{ uploadText }}
            <el-button v-if="upload.status === 'error'" data-test="upload-retry" link type="primary" @click="retry">
              {{ $t('common.retry') }}
            </el-button>
            <el-button data-test="upload-remove" link type="danger" :disabled="saving" @click="removeFile">
              {{ upload.status === 'uploading' ? $t('firmware.upload.cancelUpload') : $t('firmware.upload.remove') }}
            </el-button>
          </div>
        </div>
      </el-form-item>
      <el-form-item :label="$t('firmware.upload.version')" required>
        <el-input v-model="form.version" maxlength="32" :placeholder="$t('firmware.upload.versionPlaceholder')" :disabled="saving" />
        <div v-if="versionError" data-test="version-error" class="field-error">{{ versionError }}</div>
      </el-form-item>
      <el-form-item label="SHA-256">
        <el-input v-model="form.sha256" maxlength="64" :placeholder="$t('firmware.upload.shaPlaceholder')" :disabled="saving" />
        <div v-if="shaError" data-test="sha-error" class="field-error">{{ shaError }}</div>
      </el-form-item>
      <el-form-item :label="$t('firmware.upload.sign')">
        <el-input v-model="form.sign" type="textarea" :rows="2" maxlength="1024" :placeholder="$t('firmware.upload.signPlaceholder')" :disabled="saving" />
      </el-form-item>
      <el-form-item :label="$t('firmware.upload.signAlg')">
        <el-input v-model="form.signAlg" maxlength="32" :placeholder="$t('firmware.upload.signAlgPlaceholder')" :disabled="saving" />
        <div v-if="signAlgError" data-test="sign-alg-error" class="field-error">{{ signAlgError }}</div>
      </el-form-item>
      <el-form-item :label="$t('firmware.upload.note')">
        <el-input v-model="form.description" maxlength="256" show-word-limit :disabled="saving" />
      </el-form-item>
    </el-form>
    <p class="cd-muted note">{{ $t('firmware.upload.footnote') }}</p>
    <el-alert v-if="error" data-test="upload-error" type="error" show-icon :closable="false" :title="error" />

    <template #footer>
      <span v-if="saveHint" data-test="submit-hint" class="cd-muted submit-hint">{{ saveHint }}</span>
      <el-button :disabled="saving" @click="visible = false">{{ $t('common.cancel') }}</el-button>
      <el-button data-test="upload-submit" type="primary" :loading="saving" :disabled="!canSave" @click="save">
        {{ $t('common.save') }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.field-error {
  width: 100%;
  color: var(--el-color-danger);
  font-size: 12px;
  line-height: 1.5;
}
.file-upload {
  width: 100%;
  margin-top: var(--cd-space-1);
}
.status {
  font-size: 12px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
  word-break: break-all;
}
.status.is-done {
  color: var(--el-color-success);
}
.status.is-error {
  color: var(--el-color-danger);
}
.note {
  margin: 0 0 var(--cd-space-2);
}
.submit-hint {
  margin-right: var(--cd-space-2);
  font-size: 12px;
}
</style>

<script setup lang="ts">
/**
 * 上传固件包对话框（V0.4-C spec 7，产品详情「固件」标签）：版本号、固件文件，可选 SHA-256 校验值、厂商签名与算法、说明。
 * - 前端先按服务端同一规则校验：版本号格式、文件 1 字节～64 MiB、校验值为 64 位十六进制、有签名时必须填算法；不合规时「上传」禁用并就地提示。
 * - 上传时显示进度条与「已传 / 总大小」；文件发完后（100 %）服务端还要逐块写库并计算 SHA-256，大文件需数秒，
 *   此时进度条转为不确定样式并提示「服务器正在保存」，按钮显示「保存中」，避免停在 100 % 像卡住。
 *   上传中不能关闭（关闭不会中止已发出的请求，避免误以为已取消）。
 * - 选了文件但还不能上传时，在按钮旁说明原因（如「请先填写版本号」），而不是只把按钮置灰。
 * - 成功后发出 uploaded（包视图）并关闭；失败按错误码显示中文（CHECKSUM_MISMATCH、PACKAGE_VERSION_EXISTS 等），保留已填内容。
 */
import { computed, reactive, ref, watch } from 'vue'
import { firmwareApi } from '@/api/ota'
import { problemCode, problemMessage } from '@/api/errors'
import type { FirmwarePackageView } from '@/api/types'
import { formatBytes, MAX_PACKAGE_BYTES, otaErrorText, validSha256, validVersion, VERSION_HINT } from '@/utils/ota'

const props = defineProps<{ productKey: string }>()
const visible = defineModel<boolean>({ required: true })
const emit = defineEmits<{ uploaded: [pkg: FirmwarePackageView] }>()

const form = reactive({ version: '', sha256: '', sign: '', signAlg: '', description: '' })
const file = ref<File | null>(null)
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
const progress = ref(0)
const error = ref('')

const versionError = computed(() => (form.version.trim() && !validVersion(form.version.trim()) ? VERSION_HINT : ''))
const fileError = computed(() => {
  if (!file.value) return ''
  if (file.value.size === 0) return '固件文件不能为空'
  if (file.value.size > MAX_PACKAGE_BYTES) return `固件文件不能超过 64 MiB（所选文件 ${formatBytes(file.value.size)}）`
  return ''
})
const shaError = computed(() => (form.sha256.trim() && !validSha256(form.sha256.trim()) ? 'SHA-256 应为 64 位十六进制' : ''))
const signAlgError = computed(() => (form.sign.trim() && !form.signAlg.trim() ? '填写了签名时必须填写签名算法' : ''))

/** 可以上传：版本与文件都已填写且全部校验通过，且不在上传中 */
const canSubmit = computed(
  () =>
    !uploading.value &&
    !!form.version.trim() &&
    !!file.value &&
    !versionError.value &&
    !fileError.value &&
    !shaError.value &&
    !signAlgError.value,
)

/** 已发出的字节数（按进度百分比折算，用于「已传 / 总大小」） */
const sentBytes = computed(() => (file.value ? Math.round((file.value.size * progress.value) / 100) : 0))
/** 文件已全部发出、在等服务端写库与校验 */
const saving = computed(() => uploading.value && progress.value >= 100)
/** 上传中的状态文字 */
const statusText = computed(() => {
  if (!uploading.value || !file.value) return ''
  if (saving.value) return `文件已发送（${formatBytes(file.value.size)}），服务器正在保存并计算校验值，请稍候…`
  return `正在上传：已传 ${formatBytes(sentBytes.value)} / ${formatBytes(file.value.size)}`
})
/** 已选文件但上传按钮不可用时的原因；校验错误已在字段下提示，这里只补「缺什么」 */
const submitHint = computed(() => {
  if (uploading.value || !file.value || fileError.value) return ''
  if (!form.version.trim()) return '请先填写版本号'
  if (versionError.value || shaError.value || signAlgError.value) return '请先修正上面标红的字段'
  return ''
})

/** 回到初始状态（打开时调用） */
function reset() {
  Object.assign(form, { version: '', sha256: '', sign: '', signAlg: '', description: '' })
  file.value = null
  uploading.value = false
  progress.value = 0
  error.value = ''
  if (fileInput.value) fileInput.value.value = ''
}

watch(
  visible,
  (open) => {
    if (open) reset()
  },
  { immediate: true },
)

function onFileChange(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0] ?? null
  error.value = ''
}

/** 上传：进度条实时更新；成功发出 uploaded 并关闭，失败显示中文原因 */
async function submit() {
  if (!canSubmit.value || !file.value) return
  uploading.value = true
  progress.value = 0
  error.value = ''
  try {
    const pkg = await firmwareApi.upload(props.productKey, { ...form }, file.value, (p) => (progress.value = p))
    emit('uploaded', pkg)
    visible.value = false
  } catch (e) {
    error.value = otaErrorText(problemCode(e)) ?? problemMessage(e)
  } finally {
    uploading.value = false
  }
}

/** 上传中不允许关闭 */
function beforeClose(done: () => void) {
  if (!uploading.value) done()
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="上传固件"
    width="min(560px, 94vw)"
    :close-on-click-modal="false"
    :before-close="beforeClose"
  >
    <el-form label-width="96px" @submit.prevent>
      <el-form-item label="版本号" required>
        <el-input v-model="form.version" maxlength="32" placeholder="如 1.1.0" :disabled="uploading" />
        <div v-if="versionError" data-test="version-error" class="field-error">{{ versionError }}</div>
      </el-form-item>
      <el-form-item label="固件文件" required>
        <input ref="fileInput" type="file" :disabled="uploading" @change="onFileChange" />
        <span v-if="file && !fileError" class="cd-muted size">{{ formatBytes(file.size) }}</span>
        <div v-if="fileError" data-test="file-error" class="field-error">{{ fileError }}</div>
      </el-form-item>
      <el-form-item label="SHA-256">
        <el-input v-model="form.sha256" maxlength="64" placeholder="可选；填写后平台核对，防止传错文件" :disabled="uploading" />
        <div v-if="shaError" data-test="sha-error" class="field-error">{{ shaError }}</div>
      </el-form-item>
      <el-form-item label="厂商签名">
        <el-input v-model="form.sign" type="textarea" :rows="2" maxlength="1024" placeholder="可选；平台只保存并原样下发，由设备验签" :disabled="uploading" />
      </el-form-item>
      <el-form-item label="签名算法">
        <el-input v-model="form.signAlg" maxlength="32" placeholder="如 ECDSA-SHA256；填写签名时必填" :disabled="uploading" />
        <div v-if="signAlgError" data-test="sign-alg-error" class="field-error">{{ signAlgError }}</div>
      </el-form-item>
      <el-form-item label="说明">
        <el-input v-model="form.description" maxlength="256" show-word-limit :disabled="uploading" />
      </el-form-item>
    </el-form>
    <p class="cd-muted note">文件不超过 64 MiB；平台计算并保存 SHA-256，随升级通知下发给设备校验。</p>
    <div v-if="uploading" class="progress">
      <el-progress
        data-test="upload-progress"
        :percentage="saving ? 100 : progress"
        :indeterminate="saving"
        :duration="2"
        :stroke-width="10"
      />
      <div data-test="upload-status" class="cd-muted status">{{ statusText }}</div>
    </div>
    <el-alert v-if="error" data-test="upload-error" type="error" show-icon :closable="false" :title="error" />

    <template #footer>
      <span v-if="submitHint" data-test="submit-hint" class="cd-muted submit-hint">{{ submitHint }}</span>
      <el-button :disabled="uploading" @click="visible = false">取消</el-button>
      <el-button data-test="upload-submit" type="primary" :loading="uploading" :disabled="!canSubmit" @click="submit">
        {{ saving ? '保存中' : uploading ? '上传中' : '上传' }}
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
.size {
  margin-left: var(--cd-space-2);
}
.note {
  margin: 0 0 var(--cd-space-2);
}
.progress {
  margin-bottom: var(--cd-space-2);
}
.status {
  margin-top: var(--cd-space-1);
  font-size: 12px;
}
.submit-hint {
  margin-right: var(--cd-space-2);
  font-size: 12px;
}
</style>
